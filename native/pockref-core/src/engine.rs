use crate::geometry::{image_aabb, markup_stroke_points, markup_text_corners, Point, Rect, Size};
use crate::model::{
    array, flag, id, invalid, merge_object, normalize_scene, number_or, object,
    validate_group_records, validate_groups, validate_image, validate_markup, validate_metadata,
    CoreError, ScenePatch, SceneSnapshot, MARKUP_KEYS,
};
use serde_json::{json, Value};
use std::collections::{BTreeMap, HashMap, HashSet, VecDeque};

pub const DEFAULT_HISTORY_LIMIT: usize = 128;
pub const DEFAULT_HISTORY_BYTES: usize = 32 * 1024 * 1024;
const MAX_BATCH_DEPTH: usize = 32;

#[derive(Clone, Debug)]
struct Change {
    before: Option<Value>,
    after: Option<Value>,
}

#[derive(Default, Debug)]
struct Delta {
    images: BTreeMap<String, Change>,
    fields: BTreeMap<String, Change>,
    order_before: Option<Vec<String>>,
    order_after: Option<Vec<String>>,
}

impl Delta {
    fn is_empty(&self) -> bool {
        self.images.is_empty() && self.fields.is_empty() && self.order_before == self.order_after
    }

    fn merge(&mut self, next: Self) {
        fn merge_changes(target: &mut BTreeMap<String, Change>, next: BTreeMap<String, Change>) {
            for (key, change) in next {
                target
                    .entry(key)
                    .and_modify(|old| old.after = change.after.clone())
                    .or_insert(change);
            }
            target.retain(|_, change| change.before != change.after);
        }
        merge_changes(&mut self.images, next.images);
        merge_changes(&mut self.fields, next.fields);
        if next.order_before.is_some() {
            if self.order_before.is_none() {
                self.order_before = next.order_before;
            }
            self.order_after = next.order_after;
        }
        if self.order_before == self.order_after {
            self.order_before = None;
            self.order_after = None;
        }
    }

    fn byte_size(&self) -> usize {
        let values = self
            .images
            .iter()
            .chain(self.fields.iter())
            .map(|(key, change)| {
                key.len()
                    + change.before.as_ref().map_or(0, |v| v.to_string().len())
                    + change.after.as_ref().map_or(0, |v| v.to_string().len())
            })
            .sum::<usize>();
        values.saturating_add(
            self.order_before
                .iter()
                .chain(self.order_after.iter())
                .flatten()
                .map(String::len)
                .sum::<usize>(),
        )
    }
}

/// Records only touched values. A failed transaction restores them in place.
#[derive(Default)]
struct Transaction {
    images: BTreeMap<String, Option<Value>>,
    fields: BTreeMap<String, Option<Value>>,
    order_before: Option<Vec<String>>,
}

fn image_order(scene: &Value) -> Vec<String> {
    scene["images"]
        .as_array()
        .unwrap()
        .iter()
        .map(|image| image["id"].as_str().unwrap().to_owned())
        .collect()
}

fn restore_images(
    scene: &mut Value,
    values: impl Iterator<Item = (String, Option<Value>)>,
    order: Option<&Vec<String>>,
) {
    let images = scene["images"].as_array_mut().unwrap();
    for (image_id, value) in values {
        let index = images.iter().position(|image| image["id"] == image_id);
        match (index, value) {
            (Some(index), Some(value)) => images[index] = value,
            (Some(index), None) => {
                images.remove(index);
            }
            (None, Some(value)) => images.push(value),
            (None, None) => {}
        }
    }
    if let Some(order) = order {
        let positions: HashMap<_, _> = order
            .iter()
            .enumerate()
            .map(|(index, id)| (id.as_str(), index))
            .collect();
        images.sort_by_key(|image| {
            positions
                .get(image["id"].as_str().unwrap())
                .copied()
                .unwrap_or(usize::MAX)
        });
    }
}

impl Transaction {
    fn image(&mut self, scene: &mut Value, image_id: &str, value: Option<Value>) {
        let previous = scene["images"]
            .as_array()
            .unwrap()
            .iter()
            .position(|image| image["id"] == image_id);
        self.images
            .entry(image_id.to_owned())
            .or_insert_with(|| previous.map(|index| scene["images"][index].clone()));
        if previous.is_none() != value.is_none() && self.order_before.is_none() {
            self.order_before = Some(image_order(scene));
        }
        let images = scene["images"].as_array_mut().unwrap();
        match (previous, value) {
            (Some(index), Some(value)) => images[index] = value,
            (Some(index), None) => {
                images.remove(index);
            }
            (None, Some(value)) => images.push(value),
            (None, None) => {}
        }
    }

    fn field(&mut self, scene: &mut Value, key: &str, value: Option<Value>) {
        self.fields
            .entry(key.to_owned())
            .or_insert_with(|| scene.get(key).cloned());
        let root = scene.as_object_mut().unwrap();
        if let Some(value) = value {
            root.insert(key.to_owned(), value);
        } else {
            root.remove(key);
        }
    }

    fn rollback(self, scene: &mut Value) {
        restore_images(scene, self.images.into_iter(), self.order_before.as_ref());
        for (key, value) in self.fields {
            let root = scene.as_object_mut().unwrap();
            if let Some(value) = value {
                root.insert(key, value);
            } else {
                root.remove(&key);
            }
        }
    }

    fn finish(self, scene: &Value) -> Delta {
        let mut delta = Delta::default();
        for (key, before) in self.images {
            let after = scene["images"]
                .as_array()
                .unwrap()
                .iter()
                .find(|image| image["id"] == key)
                .cloned();
            if before != after {
                delta.images.insert(key, Change { before, after });
            }
        }
        for (key, before) in self.fields {
            let after = scene.get(&key).cloned();
            if before != after {
                delta.fields.insert(key, Change { before, after });
            }
        }
        if let Some(before) = self.order_before {
            let after = image_order(scene);
            if before != after {
                delta.order_before = Some(before);
                delta.order_after = Some(after);
            }
        }
        delta
    }
}

type MarkupMembership = HashMap<Vec<String>, HashSet<String>>;

#[derive(Default)]
struct Gesture {
    delta: Delta,
    membership: MarkupMembership,
}

struct HistoryEntry {
    delta: Delta,
    bytes: usize,
}

/// Access is serialized by the host. Source file lifetimes belong to the host.
pub struct SceneEngine {
    scene: Value,
    revision: u64,
    undo: VecDeque<HistoryEntry>,
    redo: Vec<HistoryEntry>,
    undo_bytes: usize,
    gesture: Option<Gesture>,
    history_limit: usize,
    history_bytes: usize,
    closed: bool,
}

impl SceneEngine {
    pub fn new(scene: Value) -> Result<Self, CoreError> {
        Self::with_history_limits(scene, DEFAULT_HISTORY_LIMIT, DEFAULT_HISTORY_BYTES)
    }

    pub fn with_history_limits(
        scene: Value,
        entries: usize,
        bytes: usize,
    ) -> Result<Self, CoreError> {
        Ok(Self {
            scene: normalize_scene(scene)?,
            revision: 0,
            undo: VecDeque::new(),
            redo: Vec::new(),
            undo_bytes: 0,
            gesture: None,
            history_limit: entries,
            history_bytes: bytes,
            closed: false,
        })
    }

    pub fn scene(&self) -> &Value {
        &self.scene
    }

    pub fn snapshot(&self) -> SceneSnapshot {
        SceneSnapshot {
            revision: self.revision,
            scene: self.scene.clone(),
            can_undo: !self.closed && !self.undo.is_empty(),
            can_redo: !self.closed && self.gesture.is_none() && !self.redo.is_empty(),
        }
    }

    /// Legacy ingestion establishes a new baseline and discards edit history.
    pub fn synchronize(&mut self, scene: Value) -> Result<ScenePatch, CoreError> {
        self.ensure_open()?;
        let scene = normalize_scene(scene)?;
        let previous_revision = self.revision;
        let changed = self.scene != scene;
        if changed {
            self.ensure_revision()?;
        }
        let delta = diff_scene(&self.scene, &scene);
        self.scene = scene;
        if changed {
            self.revision += 1;
        }
        self.undo.clear();
        self.redo.clear();
        self.undo_bytes = 0;
        self.gesture = None;
        Ok(self.patch(&delta, previous_revision))
    }

    pub fn apply(&mut self, command: Value) -> Result<ScenePatch, CoreError> {
        self.ensure_open()?;
        object(&command, "command")?;
        let command_type = command["type"]
            .as_str()
            .ok_or_else(|| invalid("command.type must be a string"))?;
        match command_type {
            "replaceScene" => self.synchronize(
                command
                    .get("scene")
                    .cloned()
                    .ok_or_else(|| invalid("missing scene"))?,
            ),
            "beginGesture" => {
                if self.gesture.is_some() {
                    return Err(invalid("a gesture is already active"));
                }
                self.gesture = Some(Gesture::default());
                Ok(self.patch(&Delta::default(), self.revision))
            }
            "endGesture" => {
                let gesture = self
                    .gesture
                    .take()
                    .ok_or_else(|| invalid("no active gesture"))?;
                if !gesture.delta.is_empty() {
                    self.push_history(gesture.delta);
                }
                Ok(self.patch(&Delta::default(), self.revision))
            }
            "cancelGesture" => {
                if self.gesture.is_none() {
                    return Err(invalid("no active gesture"));
                }
                self.ensure_revision()?;
                let gesture = self.gesture.take().unwrap();
                let previous_revision = self.revision;
                let delta = self.restore_delta(&gesture.delta, false);
                if !delta.is_empty() {
                    self.revision += 1;
                }
                Ok(self.patch(&delta, previous_revision))
            }
            "undo" | "redo" => self.history(command_type == "redo"),
            "resetHistory" => {
                if self.gesture.is_some() {
                    return Err(invalid(
                        "finish or cancel the gesture before resetting history",
                    ));
                }
                self.undo.clear();
                self.redo.clear();
                self.undo_bytes = 0;
                Ok(self.patch(&Delta::default(), self.revision))
            }
            _ => self.transact(&command),
        }
    }

    /// Samples are editing commands or scene-diff batches. An omitted type
    /// retains the original incremental-transform shorthand. Outside a gesture
    /// this forms one undo entry, while an explicit gesture absorbs this entry.
    pub fn apply_gesture_batch(&mut self, samples: Vec<Value>) -> Result<ScenePatch, CoreError> {
        self.ensure_open()?;
        let commands: Vec<_> = samples
            .into_iter()
            .map(|mut sample| {
                object(&sample, "gesture sample")?;
                if sample.get("type").is_none() {
                    sample["type"] = json!("transform");
                }
                Ok(sample)
            })
            .collect::<Result<_, CoreError>>()?;
        self.transact(&json!({"type":"batch", "commands":commands}))
    }

    pub fn close(&mut self) {
        self.closed = true;
        self.undo.clear();
        self.redo.clear();
        self.undo_bytes = 0;
        self.gesture = None;
    }

    fn ensure_open(&self) -> Result<(), CoreError> {
        if self.closed {
            Err(CoreError::Closed)
        } else {
            Ok(())
        }
    }

    fn ensure_revision(&self) -> Result<(), CoreError> {
        if self.revision == u64::MAX {
            Err(invalid("revision exhausted"))
        } else {
            Ok(())
        }
    }

    fn transact(&mut self, command: &Value) -> Result<ScenePatch, CoreError> {
        self.ensure_revision()?;
        let mut transaction = Transaction::default();
        let mut membership = self
            .gesture
            .as_ref()
            .map_or_else(HashMap::new, |g| g.membership.clone());
        let result = execute(
            &mut self.scene,
            command,
            &mut transaction,
            &mut membership,
            0,
        )
        .and_then(|_| {
            // Group references can change only when groups or image membership
            // are touched. Geometry and appearance edits preserve both.
            if transaction.fields.contains_key("groups") || transaction.order_before.is_some() {
                validate_groups(
                    &self.scene["groups"],
                    self.scene["images"].as_array().unwrap(),
                )?;
            }
            Ok(())
        });
        if let Err(error) = result {
            transaction.rollback(&mut self.scene);
            return Err(error);
        }
        let delta = transaction.finish(&self.scene);
        let previous_revision = self.revision;
        if !delta.is_empty() {
            self.revision += 1;
        }
        let mut patch = self.patch(&delta, previous_revision);
        if let Some(gesture) = &mut self.gesture {
            gesture.delta.merge(delta);
            gesture.membership = membership;
        } else if !delta.is_empty() {
            self.push_history(delta);
        }
        patch.can_undo = !self.undo.is_empty();
        patch.can_redo = self.gesture.is_none() && !self.redo.is_empty();
        Ok(patch)
    }

    fn push_history(&mut self, delta: Delta) {
        self.redo.clear();
        let bytes = delta.byte_size();
        self.undo_bytes = self.undo_bytes.saturating_add(bytes);
        self.undo.push_back(HistoryEntry { delta, bytes });
        while self.undo.len() > self.history_limit || self.undo_bytes > self.history_bytes {
            if let Some(oldest) = self.undo.pop_front() {
                self.undo_bytes = self.undo_bytes.saturating_sub(oldest.bytes);
            } else {
                break;
            }
        }
    }

    fn history(&mut self, redo: bool) -> Result<ScenePatch, CoreError> {
        if self.gesture.is_some() {
            return Err(invalid(
                "finish or cancel the active gesture before undo/redo",
            ));
        }
        self.ensure_revision()?;
        let item = if redo {
            self.redo.pop()
        } else {
            self.undo.pop_back()
        };
        let Some(item) = item else {
            return Ok(self.patch(&Delta::default(), self.revision));
        };
        let previous_revision = self.revision;
        let delta = self.restore_delta(&item.delta, redo);
        self.revision += 1;
        if redo {
            self.undo_bytes = self.undo_bytes.saturating_add(item.bytes);
            self.undo.push_back(item);
        } else {
            self.undo_bytes = self.undo_bytes.saturating_sub(item.bytes);
            self.redo.push(item);
        }
        Ok(self.patch(&delta, previous_revision))
    }

    fn restore_delta(&mut self, delta: &Delta, forward: bool) -> Delta {
        let mut transaction = Transaction::default();
        if delta.order_before.is_some() || delta.order_after.is_some() {
            transaction.order_before = Some(image_order(&self.scene));
        }
        for (image_id, change) in &delta.images {
            transaction.image(
                &mut self.scene,
                image_id,
                if forward {
                    change.after.clone()
                } else {
                    change.before.clone()
                },
            );
        }
        let order = if forward {
            &delta.order_after
        } else {
            &delta.order_before
        };
        if let Some(order) = order {
            // Transaction order must precede restoration for a coherent patch.
            restore_images(&mut self.scene, std::iter::empty(), Some(order));
        }
        for (key, change) in &delta.fields {
            transaction.field(
                &mut self.scene,
                key,
                if forward {
                    change.after.clone()
                } else {
                    change.before.clone()
                },
            );
        }
        transaction.finish(&self.scene)
    }

    fn patch(&self, delta: &Delta, previous_revision: u64) -> ScenePatch {
        let groups = delta
            .fields
            .get("groups")
            .map(|change| record_collection_delta(change.before.as_ref(), change.after.as_ref()));
        let mut markup = serde_json::Map::new();
        for key in ["markupStrokes", "markupTexts", "markupLayers"] {
            if let Some(change) = delta.fields.get(key) {
                markup.insert(
                    key.to_owned(),
                    record_collection_delta(change.before.as_ref(), change.after.as_ref()),
                );
            }
        }
        if let Some(change) = delta.fields.get("activeMarkupLayerId") {
            if let Some(value) = &change.after {
                markup.insert("activeMarkupLayerId".to_owned(), value.clone());
            }
        }
        let markup = (!markup.is_empty()).then_some(Value::Object(markup));
        let mut metadata_upsert = serde_json::Map::new();
        let mut metadata_removed = Vec::new();
        for (key, change) in &delta.fields {
            if key == "groups" || MARKUP_KEYS.contains(&key.as_str()) {
                continue;
            }
            if let Some(value) = &change.after {
                metadata_upsert.insert(key.clone(), value.clone());
            } else {
                metadata_removed.push(key.clone());
            }
        }
        let metadata = (!metadata_upsert.is_empty() || !metadata_removed.is_empty())
            .then(|| json!({"upsert":metadata_upsert,"removedKeys":metadata_removed}));
        ScenePatch {
            previous_revision,
            revision: self.revision,
            images: if delta.images.len() <= 1 {
                delta
                    .images
                    .values()
                    .filter_map(|change| change.after.clone())
                    .collect()
            } else {
                self.scene["images"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .filter(|image| delta.images.contains_key(image["id"].as_str().unwrap()))
                    .cloned()
                    .collect()
            },
            removed_image_ids: delta
                .images
                .iter()
                .filter(|(_, change)| change.after.is_none())
                .map(|(id, _)| id.clone())
                .collect(),
            image_order: delta.order_after.clone(),
            groups,
            markup,
            metadata,
            can_undo: !self.undo.is_empty(),
            can_redo: self.gesture.is_none() && !self.redo.is_empty(),
        }
    }
}

fn diff_scene(before: &Value, after: &Value) -> Delta {
    let mut delta = Delta::default();
    let before_images = before["images"].as_array().unwrap();
    let after_images = after["images"].as_array().unwrap();
    let old_by_id: HashMap<_, _> = before_images
        .iter()
        .map(|image| (image["id"].as_str().unwrap(), image))
        .collect();
    let new_by_id: HashMap<_, _> = after_images
        .iter()
        .map(|image| (image["id"].as_str().unwrap(), image))
        .collect();
    for (image_id, old) in &old_by_id {
        let next = new_by_id.get(image_id).map(|image| (*image).clone());
        if next.as_ref() != Some(old) {
            delta.images.insert(
                (*image_id).to_owned(),
                Change {
                    before: Some((*old).clone()),
                    after: next,
                },
            );
        }
    }
    for (image_id, image) in &new_by_id {
        if !old_by_id.contains_key(image_id) {
            delta.images.insert(
                (*image_id).to_owned(),
                Change {
                    before: None,
                    after: Some((*image).clone()),
                },
            );
        }
    }
    let old_order = before_images
        .iter()
        .map(|image| image["id"].as_str().unwrap().to_owned())
        .collect::<Vec<_>>();
    let new_order = after_images
        .iter()
        .map(|image| image["id"].as_str().unwrap().to_owned())
        .collect::<Vec<_>>();
    if old_order != new_order {
        delta.order_before = Some(old_order);
        delta.order_after = Some(new_order);
    }
    for (key, value) in before.as_object().unwrap() {
        if key == "images" {
            continue;
        }
        if after.get(key) != Some(value) {
            delta.fields.insert(
                key.clone(),
                Change {
                    before: Some(value.clone()),
                    after: after.get(key).cloned(),
                },
            );
        }
    }
    for (key, value) in after.as_object().unwrap() {
        if key != "images" && !before.as_object().unwrap().contains_key(key) {
            delta.fields.insert(
                key.clone(),
                Change {
                    before: None,
                    after: Some(value.clone()),
                },
            );
        }
    }
    delta
}

fn record_collection_delta(before: Option<&Value>, after: Option<&Value>) -> Value {
    let before = before
        .and_then(Value::as_array)
        .map(Vec::as_slice)
        .unwrap_or(&[]);
    let after = after
        .and_then(Value::as_array)
        .map(Vec::as_slice)
        .unwrap_or(&[]);
    let old_by_id: HashMap<_, _> = before
        .iter()
        .map(|record| (record["id"].as_str().unwrap(), record))
        .collect();
    let new_by_id: HashMap<_, _> = after
        .iter()
        .map(|record| (record["id"].as_str().unwrap(), record))
        .collect();
    let upsert: Vec<_> = after
        .iter()
        .filter(|record| old_by_id.get(record["id"].as_str().unwrap()).copied() != Some(*record))
        .cloned()
        .collect();
    let removed_ids: Vec<_> = before
        .iter()
        .filter(|record| !new_by_id.contains_key(record["id"].as_str().unwrap()))
        .map(|record| record["id"].clone())
        .collect();
    let old_order: Vec<_> = before.iter().map(|record| record["id"].clone()).collect();
    let new_order: Vec<_> = after.iter().map(|record| record["id"].clone()).collect();
    let mut delta = json!({"upsert":upsert,"removedIds":removed_ids});
    if old_order != new_order {
        delta["order"] = Value::Array(new_order);
    }
    delta
}

fn markup_section(scene: &Value) -> Value {
    Value::Object(
        MARKUP_KEYS
            .iter()
            .map(|key| ((*key).to_owned(), scene[*key].clone()))
            .collect(),
    )
}

fn metadata_section(scene: &Value) -> Value {
    Value::Object(
        scene
            .as_object()
            .unwrap()
            .iter()
            .filter(|(key, _)| {
                !matches!(key.as_str(), "images" | "groups") && !MARKUP_KEYS.contains(&key.as_str())
            })
            .map(|(key, value)| (key.clone(), value.clone()))
            .collect(),
    )
}

fn command_ids(command: &Value) -> Result<HashSet<String>, CoreError> {
    let mut result = HashSet::new();
    for value in array(
        command
            .get("ids")
            .or_else(|| command.get("imageIds"))
            .unwrap_or(&Value::Null),
        "ids",
    )? {
        let id = value
            .as_str()
            .filter(|s| !s.is_empty())
            .ok_or_else(|| invalid("ids must contain nonempty strings"))?;
        if !result.insert(id.to_owned()) {
            return Err(invalid("duplicate command id"));
        }
    }
    Ok(result)
}

fn execute(
    scene: &mut Value,
    command: &Value,
    transaction: &mut Transaction,
    membership: &mut MarkupMembership,
    depth: usize,
) -> Result<(), CoreError> {
    object(command, "command")?;
    if depth > MAX_BATCH_DEPTH {
        return Err(invalid("batch nesting limit exceeded"));
    }
    let kind = command["type"]
        .as_str()
        .ok_or_else(|| invalid("command.type must be a string"))?;
    match kind {
        "batch" => {
            for child in array(&command["commands"], "commands")? {
                execute(scene, child, transaction, membership, depth + 1)?;
            }
        }
        "upsertImages" => {
            let updates = array(&command["images"], "images")?;
            let mut seen = HashSet::new();
            let mut images = Vec::with_capacity(updates.len());
            for update in updates {
                object(update, "image update")?;
                let image_id = id(update)?;
                if !seen.insert(image_id) {
                    return Err(invalid("duplicate image update id"));
                }
                let old = scene["images"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .find(|old| old["id"] == image_id);
                let mut image = old.cloned().unwrap_or_else(|| json!({}));
                merge_object(&mut image, update);
                validate_image(&image)?;
                images.push((image_id.to_owned(), image));
            }
            for (image_id, image) in images {
                transaction.image(scene, &image_id, Some(image));
            }
        }
        "flip" | "setColorAdjust" => {
            let ids = command_ids(command)?;
            let horizontal = if kind == "flip" {
                command["horizontal"]
                    .as_bool()
                    .ok_or_else(|| invalid("flip.horizontal must be a boolean"))?
            } else {
                true
            };
            let mut adjust = json!({});
            if kind == "setColorAdjust" {
                for key in ["brightness", "contrast", "saturation"] {
                    if let Some(value) = command.get(key) {
                        crate::model::number(value, key)?;
                        adjust[key] = value.clone();
                    }
                }
            }
            let mut updates = Vec::new();
            for image_id in ids {
                let image = scene["images"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .find(|image| image["id"] == image_id)
                    .ok_or_else(|| invalid(format!("unknown image id {image_id}")))?;
                let mut updated = image.clone();
                if kind == "flip" {
                    if image_edit_blocked(scene, command, image) {
                        continue;
                    }
                    let key = if horizontal { "flipX" } else { "flipY" };
                    updated[key] = json!(!flag(image, key));
                } else {
                    if !updated["colorAdjust"].is_object() {
                        updated["colorAdjust"] = json!({});
                    }
                    merge_object(&mut updated["colorAdjust"], &adjust);
                    if adjust
                        .get("saturation")
                        .and_then(Value::as_f64)
                        .is_some_and(|s| s > -0.9)
                    {
                        updated["posterizeLevels"] = Value::Null;
                    }
                }
                validate_image(&updated)?;
                updates.push((image_id, updated));
            }
            for (id, image) in updates {
                transaction.image(scene, &id, Some(image));
            }
        }
        "removeImages" => {
            let ids = command_ids(command)?;
            for image_id in &ids {
                transaction.image(scene, image_id, None);
            }
            let mut groups = scene["groups"].clone();
            for group in groups.as_array_mut().unwrap() {
                group["imageIds"]
                    .as_array_mut()
                    .unwrap()
                    .retain(|id| !ids.contains(id.as_str().unwrap()));
            }
            transaction.field(scene, "groups", Some(groups));
        }
        "reorderImages" => {
            let ids = command_ids(command)?;
            let order = command
                .get("ids")
                .or_else(|| command.get("imageIds"))
                .unwrap()
                .as_array()
                .unwrap();
            let images = scene["images"].as_array().unwrap();
            if images.len() != ids.len()
                || images
                    .iter()
                    .any(|image| !ids.contains(image["id"].as_str().unwrap()))
            {
                return Err(invalid("reorderImages must list every image exactly once"));
            }
            if transaction.order_before.is_none() {
                transaction.order_before = Some(image_order(scene));
            }
            let positions: HashMap<_, _> = order
                .iter()
                .enumerate()
                .map(|(index, value)| (value.as_str().unwrap(), index))
                .collect();
            scene["images"]
                .as_array_mut()
                .unwrap()
                .sort_by_key(|image| positions[image["id"].as_str().unwrap()]);
        }
        "setGroups" => {
            let groups = merge_records(&scene["groups"], &command["groups"])?;
            validate_group_records(&groups)?;
            transaction.field(scene, "groups", Some(groups));
        }
        "upsertGroups" => {
            let updates = array(&command["groups"], "groups")?;
            let mut groups = scene["groups"].clone();
            let list = groups.as_array_mut().unwrap();
            let mut seen = HashSet::new();
            for update in updates {
                object(update, "group update")?;
                let group_id = id(update)?;
                if !seen.insert(group_id) {
                    return Err(invalid("duplicate group update id"));
                }
                if let Some(old) = list.iter_mut().find(|old| old["id"] == group_id) {
                    merge_object(old, update);
                } else {
                    list.push(update.clone());
                }
            }
            validate_group_records(&groups)?;
            transaction.field(scene, "groups", Some(groups));
        }
        "removeGroups" => {
            let ids = command_ids(command)?;
            let groups = scene["groups"]
                .as_array()
                .unwrap()
                .iter()
                .filter(|group| !ids.contains(group["id"].as_str().unwrap()))
                .cloned()
                .collect();
            transaction.field(scene, "groups", Some(Value::Array(groups)));
        }
        "setMarkup" => {
            let mut markup = markup_section(scene);
            let update = command.get("markup").unwrap_or(command);
            object(update, "markup")?;
            for key in MARKUP_KEYS {
                if let Some(value) = update.get(key) {
                    markup[key] = if key == "activeMarkupLayerId" {
                        value.clone()
                    } else {
                        merge_records(&scene[key], value)?
                    };
                }
            }
            validate_markup(&markup)?;
            for key in MARKUP_KEYS {
                transaction.field(scene, key, Some(markup[key].clone()));
            }
        }
        "setMetadata" => {
            let metadata = object(&command["metadata"], "metadata")?;
            if metadata.keys().any(|key| {
                matches!(key.as_str(), "images" | "groups") || MARKUP_KEYS.contains(&key.as_str())
            }) {
                return Err(invalid(
                    "metadata cannot replace image, group or markup sections",
                ));
            }
            let mut result = metadata_section(scene);
            merge_object(&mut result, &command["metadata"]);
            validate_metadata(&result)?;
            for key in metadata.keys() {
                transaction.field(scene, key, result.get(key).cloned());
            }
        }
        "transform" => transform(scene, command, transaction, membership)?,
        "transformSelection" => transform_selection(scene, command, transaction)?,
        "crop" => crop(scene, command, transaction)?,
        "replaceScene" | "beginGesture" | "endGesture" | "cancelGesture" | "undo" | "redo"
        | "resetHistory" => {
            return Err(invalid(
                "lifecycle and history commands cannot be nested in a batch",
            ))
        }
        _ => {
            return Err(CoreError::Unsupported(format!(
                "unknown command type {kind}"
            )))
        }
    }
    Ok(())
}

fn policy_flag(scene: &Value, command: &Value, key: &str) -> bool {
    flag(scene, key) || flag(&command["policy"], key)
}

fn validate_edit_policy(command: &Value) -> Result<(), CoreError> {
    if let Some(policy) = command.get("policy") {
        object(policy, "policy")?;
        for key in ["globalImageLock", "requiresGroupFlattening"] {
            if policy.get(key).is_some_and(|v| !v.is_boolean()) {
                return Err(invalid(format!("policy.{key} must be a boolean")));
            }
        }
        if policy
            .get("editingGroupId")
            .is_some_and(|v| !v.is_null() && !v.is_string())
        {
            return Err(invalid("policy.editingGroupId must be a string or null"));
        }
    }
    Ok(())
}

/// Omitted records are removed, while retained IDs keep extension fields an
/// older host may omit when submitting a snapshot of its supported fields.
fn merge_records(previous: &Value, updates: &Value) -> Result<Value, CoreError> {
    let mut result = Vec::new();
    for update in array(updates, "records")? {
        object(update, "record")?;
        let record_id = id(update)?;
        let mut record = previous
            .as_array()
            .into_iter()
            .flatten()
            .find(|old| old["id"] == record_id)
            .cloned()
            .unwrap_or_else(|| json!({}));
        merge_object(&mut record, update);
        result.push(record);
    }
    Ok(Value::Array(result))
}

fn image_edit_blocked(scene: &Value, command: &Value, image: &Value) -> bool {
    if policy_flag(scene, command, "globalImageLock")
        || policy_flag(scene, command, "requiresGroupFlattening")
        || flag(image, "locked")
    {
        return true;
    }
    let editing = command["policy"]
        .get("editingGroupId")
        .unwrap_or(&scene["editingGroupId"])
        .as_str();
    let groups = scene["groups"].as_array().unwrap();
    groups.iter().any(|group| {
        flag(group, "positionLocked")
            && group["imageIds"].as_array().unwrap().contains(&image["id"])
    }) || editing.is_some_and(|editing| {
        !groups.iter().any(|group| {
            group["id"] == editing && group["imageIds"].as_array().unwrap().contains(&image["id"])
        })
    })
}

fn gesture_float(value: &Value, label: &str) -> Result<f32, CoreError> {
    let converted = crate::model::number(value, label)? as f32;
    if converted.is_finite() {
        Ok(converted)
    } else {
        Err(invalid(format!("{label} exceeds Float range")))
    }
}

fn gesture_point(value: &Value, label: &str) -> Result<Point, CoreError> {
    let point = Point::from_value(value)?;
    Ok(Point {
        x: gesture_float(&json!(point.x), &format!("{label}.x"))? as f64,
        y: gesture_float(&json!(point.y), &format!("{label}.y"))? as f64,
    })
}

/// Resolves the pointer-level inputs with the same Float operations used by
/// TransformHelpers.computeGroupScaleFactor and transformSelectedImage.
fn raw_gesture_transform(
    scene: &Value,
    command: &Value,
    ids: &HashSet<String>,
) -> Result<(f64, Point, f64, f64), CoreError> {
    let input = object(
        command
            .get("gestureInput")
            .ok_or_else(|| invalid("missing gestureInput"))?,
        "gestureInput",
    )?;
    let scale_change = gesture_float(
        input
            .get("scaleChange")
            .ok_or_else(|| invalid("gestureInput.scaleChange is required"))?,
        "gestureInput.scaleChange",
    )?;
    if scale_change <= 0.0 {
        return Err(invalid("gestureInput.scaleChange must be positive"));
    }
    let canvas_scale = gesture_float(
        input
            .get("canvasScale")
            .ok_or_else(|| invalid("gestureInput.canvasScale is required"))?,
        "gestureInput.canvasScale",
    )?;
    if canvas_scale <= 0.0 {
        return Err(invalid("gestureInput.canvasScale must be positive"));
    }
    let screen_pan = gesture_point(
        input
            .get("screenPan")
            .ok_or_else(|| invalid("gestureInput.screenPan is required"))?,
        "gestureInput.screenPan",
    )?;
    let world_pivot = match input
        .get("worldPivot")
        .ok_or_else(|| invalid("gestureInput.worldPivot is required"))?
    {
        Value::Null => None,
        value => Some(gesture_point(value, "gestureInput.worldPivot")?),
    };
    let selected: Vec<_> = scene["images"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|image| ids.contains(image["id"].as_str().unwrap()))
        .filter(|image| !image_edit_blocked(scene, command, image))
        .collect();
    if selected.is_empty() {
        return Ok((1.0, Point::default(), 0.0, 0.0));
    }

    let half_size = |image: &Value| -> Result<(f32, f32), CoreError> {
        let width = gesture_float(
            &json!(number_or(&image["displaySize"], "width", 0.0)?),
            "displaySize.width",
        )?;
        let height = gesture_float(
            &json!(number_or(&image["displaySize"], "height", 0.0)?),
            "displaySize.height",
        )?;
        let scale = gesture_float(&json!(number_or(image, "scale", 1.0)?), "image.scale")?;
        Ok((width * scale / 2.0, height * scale / 2.0))
    };
    let bounds = |image: &Value| -> Result<(f32, f32, f32, f32), CoreError> {
        let center = gesture_point(&image["center"], "image.center")?;
        let (half_width, half_height) = half_size(image)?;
        Ok((
            center.x as f32 - half_width,
            center.x as f32 + half_width,
            center.y as f32 - half_height,
            center.y as f32 + half_height,
        ))
    };
    let (center_x, center_y, half_width, half_height) = if selected.len() == 1 {
        let center = gesture_point(&selected[0]["center"], "image.center")?;
        let (half_width, half_height) = half_size(selected[0])?;
        (center.x as f32, center.y as f32, half_width, half_height)
    } else {
        let mut left = f32::INFINITY;
        let mut right = f32::NEG_INFINITY;
        let mut top = f32::INFINITY;
        let mut bottom = f32::NEG_INFINITY;
        for image in &selected {
            let (image_left, image_right, image_top, image_bottom) = bounds(image)?;
            left = left.min(image_left);
            right = right.max(image_right);
            top = top.min(image_top);
            bottom = bottom.max(image_bottom);
        }
        (
            (left + right) / 2.0,
            (top + bottom) / 2.0,
            (right - left) / 2.0,
            (bottom - top) / 2.0,
        )
    };

    let mut effective_scale = scale_change;
    for image in &selected {
        let image_scale = gesture_float(&json!(number_or(image, "scale", 1.0)?), "image.scale")?;
        let raw_scale = image_scale * scale_change;
        let clamped_scale = raw_scale.clamp(0.1, 8.0);
        if raw_scale != clamped_scale {
            effective_scale = clamped_scale / image_scale;
            break;
        }
    }

    let aabb_center = Point {
        x: center_x as f64,
        y: center_y as f64,
    };
    let mut pivot = aabb_center;
    let mut extra_pan_x = 0.0_f32;
    let mut extra_pan_y = 0.0_f32;
    if let Some(world_pivot) = world_pivot {
        let delta_x = world_pivot.x as f32 - center_x;
        let delta_y = world_pivot.y as f32 - center_y;
        let pivot_distance = (delta_x * delta_x + delta_y * delta_y).sqrt();
        let half_diagonal = half_width.hypot(half_height);
        if pivot_distance <= half_diagonal * 1.5 {
            if selected.len() == 1 {
                pivot = world_pivot;
            } else {
                let center_pan = (effective_scale - 1.0) / effective_scale;
                extra_pan_x = (center_x - world_pivot.x as f32) * center_pan;
                extra_pan_y = (center_y - world_pivot.y as f32) * center_pan;
            }
        }
    }
    let dx = screen_pan.x as f32 / canvas_scale + extra_pan_x;
    let dy = screen_pan.y as f32 / canvas_scale + extra_pan_y;
    Ok((effective_scale as f64, pivot, dx as f64, dy as f64))
}

/// Transforms address precisely the caller's filtered IDs. Toolbar commands
/// clamp explicit scales, while interactive commands match gesture semantics.
fn transform_selection(
    scene: &mut Value,
    command: &Value,
    transaction: &mut Transaction,
) -> Result<(), CoreError> {
    let ids = command_ids(command)?;
    let raw_gesture = command.get("gestureInput").is_some();
    let interactive = match command.get("interactive") {
        Some(value) => value
            .as_bool()
            .ok_or_else(|| invalid("transformSelection interactive must be a boolean"))?,
        None => raw_gesture,
    };
    if raw_gesture && !interactive {
        return Err(invalid(
            "transformSelection gestureInput requires interactive=true",
        ));
    }
    validate_edit_policy(command)?;
    let (scale, pivot, dx, dy) = if raw_gesture {
        raw_gesture_transform(scene, command, &ids)?
    } else {
        (
            number_or(command, "scale", 1.0)?,
            Point::from_value(&command["pivot"])?,
            number_or(command, "dx", 0.0)?,
            number_or(command, "dy", 0.0)?,
        )
    };
    let rotation = number_or(command, "rotationDegrees", 0.0)?;
    if scale <= 0.0 {
        return Err(invalid("transformSelection scale must be positive"));
    }
    let markup_ids = command
        .get("markupIds")
        .map(|ids| command_ids(&json!({"ids":ids})))
        .transpose()?
        .unwrap_or_default();
    for markup_id in &markup_ids {
        if !scene["markupStrokes"]
            .as_array()
            .unwrap()
            .iter()
            .chain(scene["markupTexts"].as_array().unwrap())
            .any(|item| item["id"] == *markup_id)
        {
            return Err(invalid(format!("unknown markup id {markup_id}")));
        }
    }
    let images = scene["images"].as_array().unwrap();
    for image_id in &ids {
        if !images.iter().any(|image| image["id"] == *image_id) {
            return Err(invalid(format!("unknown image id {image_id}")));
        }
    }
    let has_scale = if interactive {
        scale != 1.0
    } else {
        command.get("scale").is_some()
    };
    let has_rotation = rotation != 0.0;
    let update_scale = has_scale || interactive && has_rotation;
    let (sin, cos) = rotation.to_radians().sin_cos();
    let mut updates = Vec::new();
    for image in images
        .iter()
        .filter(|image| ids.contains(image["id"].as_str().unwrap()))
    {
        if image_edit_blocked(scene, command, image) {
            continue;
        }
        let old_scale = number_or(image, "scale", 1.0)?;
        let new_scale = if update_scale {
            (old_scale * scale).clamp(0.1, 8.0)
        } else {
            old_scale
        };
        if new_scale == old_scale && rotation == 0.0 && dx == 0.0 && dy == 0.0 {
            continue;
        }
        let effective_scale = if has_scale {
            new_scale / old_scale
        } else {
            1.0
        };
        let center = Point::from_value(&image["center"])?;
        let x = (center.x - pivot.x) * effective_scale;
        let y = (center.y - pivot.y) * effective_scale;
        let new_center = if interactive && !has_scale && !has_rotation {
            Point {
                x: center.x + dx,
                y: center.y + dy,
            }
        } else {
            Point {
                x: pivot.x + (x * cos - y * sin) + dx,
                y: pivot.y + (x * sin + y * cos) + dy,
            }
        };
        let new_rotation = number_or(image, "rotationDegrees", 0.0)? + rotation;
        if !new_center.x.is_finite() || !new_center.y.is_finite() || !new_rotation.is_finite() {
            return Err(invalid("transformSelection overflows"));
        }
        let mut updated = image.clone();
        updated["center"]["x"] = json!(new_center.x);
        updated["center"]["y"] = json!(new_center.y);
        if update_scale {
            updated["scale"] = json!(new_scale);
        }
        if rotation != 0.0 {
            updated["rotationDegrees"] = json!(new_rotation);
        }
        validate_image(&updated)?;
        image_aabb(&updated)?;
        updates.push((id(image)?.to_owned(), updated));
    }
    let moved_images = !updates.is_empty();
    for (id, image) in updates {
        transaction.image(scene, &id, Some(image));
    }
    if moved_images {
        move_markup(scene, &markup_ids, dx, dy, transaction)?;
    }
    Ok(())
}

fn crop(
    scene: &mut Value,
    command: &Value,
    transaction: &mut Transaction,
) -> Result<(), CoreError> {
    validate_edit_policy(command)?;
    let image_id = command
        .get("imageId")
        .or_else(|| command.get("id"))
        .and_then(Value::as_str)
        .filter(|id| !id.is_empty())
        .ok_or_else(|| invalid("crop.imageId must be a nonempty string"))?;
    let requested = command
        .get("cropRect")
        .ok_or_else(|| invalid("crop.cropRect is required"))?;
    let full = json!({"left":0.0,"top":0.0,"right":1.0,"bottom":1.0});
    let rect = if requested.is_null() {
        &full
    } else {
        requested
    };
    object(rect, "cropRect")?;
    let left = crate::model::number(&rect["left"], "crop.left")?;
    let top = crate::model::number(&rect["top"], "crop.top")?;
    let right = crate::model::number(&rect["right"], "crop.right")?;
    let bottom = crate::model::number(&rect["bottom"], "crop.bottom")?;
    // CropRect and commitCrop use Float arithmetic, including the strict
    // minimum-size test and the truncation to whole source pixels.
    let width = right as f32 - left as f32;
    let height = bottom as f32 - top as f32;
    if left < 0.0 || top < 0.0 || right > 1.0 || bottom > 1.0 || width <= 0.05 || height <= 0.05 {
        return Err(invalid(
            "cropRect must be normalized with width and height above 0.05",
        ));
    }
    let image = scene["images"]
        .as_array()
        .unwrap()
        .iter()
        .find(|image| image["id"] == image_id)
        .ok_or_else(|| invalid(format!("unknown image id {image_id}")))?;
    let intrinsic_width = image["intrinsicWidth"].as_u64().unwrap() as f32;
    let intrinsic_height = image["intrinsicHeight"].as_u64().unwrap() as f32;
    if width * intrinsic_width < 1.0 || height * intrinsic_height < 1.0 {
        return Err(invalid(
            "crop must cover at least one source pixel on each axis",
        ));
    }
    if image_edit_blocked(scene, command, image) {
        return Ok(());
    }
    let crop_aspect = (width / height) * (intrinsic_width / intrinsic_height);
    let old_width = image["displaySize"]["width"].as_f64().unwrap() as f32;
    let old_height = image["displaySize"]["height"].as_f64().unwrap() as f32;
    let (display_width, display_height) = if old_width / old_height > crop_aspect {
        (old_height * crop_aspect, old_height)
    } else {
        (old_width, old_width / crop_aspect)
    };
    let mut updated = image.clone();
    if left as f32 <= 0.001
        && top as f32 <= 0.001
        && right as f32 >= 0.999
        && bottom as f32 >= 0.999
    {
        updated["cropRect"] = Value::Null;
    } else {
        if !updated["cropRect"].is_object() {
            updated["cropRect"] = json!({});
        }
        merge_object(&mut updated["cropRect"], rect);
    }
    updated["displaySize"]["width"] = json!(display_width);
    updated["displaySize"]["height"] = json!(display_height);
    validate_image(&updated)?;
    image_aabb(&updated)?;
    transaction.image(scene, image_id, Some(updated));
    Ok(())
}

fn transform(
    scene: &mut Value,
    command: &Value,
    transaction: &mut Transaction,
    membership: &mut MarkupMembership,
) -> Result<(), CoreError> {
    let mut ids = command_ids(command)?;
    let dx = number_or(command, "dx", 0.0)?;
    let dy = number_or(command, "dy", 0.0)?;
    let scale = number_or(command, "scale", 1.0)?;
    let rotation = number_or(command, "rotationDegrees", 0.0)?;
    if scale <= 0.0 {
        return Err(invalid("transform scale must be positive"));
    }
    let explicit_pivot = command
        .get("pivot")
        .filter(|p| !p.is_null())
        .map(Point::from_value)
        .transpose()?;
    validate_edit_policy(command)?;
    let images = scene["images"].as_array().unwrap();
    for image_id in &ids {
        if !images.iter().any(|image| image["id"] == *image_id) {
            return Err(invalid(format!("unknown image id {image_id}")));
        }
    }
    if dx == 0.0 && dy == 0.0 && scale == 1.0 && rotation == 0.0 {
        return Ok(());
    }
    if policy_flag(scene, command, "globalImageLock")
        || policy_flag(scene, command, "requiresGroupFlattening")
    {
        return Ok(());
    }
    let editing = command["policy"]
        .get("editingGroupId")
        .unwrap_or(&scene["editingGroupId"])
        .as_str();
    let groups = scene["groups"].as_array().unwrap();
    if editing.is_none() {
        // Close transitively over overlapping move-as-unit groups.
        loop {
            let count = ids.len();
            for group in groups {
                if group["movesAsUnit"].as_bool().unwrap_or(true)
                    && group["imageIds"]
                        .as_array()
                        .unwrap()
                        .iter()
                        .any(|id| ids.contains(id.as_str().unwrap()))
                {
                    ids.extend(
                        group["imageIds"]
                            .as_array()
                            .unwrap()
                            .iter()
                            .filter_map(Value::as_str)
                            .map(str::to_owned),
                    );
                }
            }
            if ids.len() == count {
                break;
            }
        }
    }
    let locked = |image: &&Value| {
        flag(image, "locked")
            || groups.iter().any(|group| {
                flag(group, "positionLocked")
                    && group["imageIds"]
                        .as_array()
                        .unwrap()
                        .iter()
                        .any(|id| *id == image["id"])
            })
            || editing.is_some_and(|group_id| {
                !groups.iter().any(|group| {
                    group["id"] == group_id
                        && group["imageIds"]
                            .as_array()
                            .unwrap()
                            .iter()
                            .any(|id| *id == image["id"])
                })
            })
    };
    let selected: Vec<_> = images
        .iter()
        .filter(|image| ids.contains(image["id"].as_str().unwrap()))
        .collect();
    // A unit containing a locked member cannot be partially transformed.
    let locked_unit = groups.iter().any(|group| {
        editing.is_none()
            && group["movesAsUnit"].as_bool().unwrap_or(true)
            && group["imageIds"]
                .as_array()
                .unwrap()
                .iter()
                .any(|id| ids.contains(id.as_str().unwrap()))
            && selected.iter().any(|image| {
                group["imageIds"].as_array().unwrap().contains(&image["id"]) && locked(image)
            })
    });
    if locked_unit {
        return Ok(());
    }
    let selected: Vec<_> = selected
        .into_iter()
        .filter(|image| !locked(image))
        .collect();
    if selected.is_empty() {
        return Ok(());
    }
    let pivot = explicit_pivot.unwrap_or(Point {
        x: selected
            .iter()
            .map(|image| image["center"]["x"].as_f64().unwrap() / selected.len() as f64)
            .sum(),
        y: selected
            .iter()
            .map(|image| image["center"]["y"].as_f64().unwrap() / selected.len() as f64)
            .sum(),
    });
    let (sin, cos) = (rotation % 360.0).to_radians().sin_cos();
    let mut replacements = Vec::with_capacity(selected.len());
    let mut moved_ids: Vec<_> = selected
        .iter()
        .map(|image| image["id"].as_str().unwrap().to_owned())
        .collect();
    moved_ids.sort();
    let markup_ids = if editing.is_none() && (dx != 0.0 || dy != 0.0) {
        if let Some(captured) = membership.get(&moved_ids) {
            captured.clone()
        } else {
            let captured = group_markup_ids(scene, &moved_ids, command)?;
            membership.insert(moved_ids, captured.clone());
            captured
        }
    } else {
        HashSet::new()
    };
    for image in selected {
        let mut updated = image.clone();
        let center = Point::from_value(&image["center"])?;
        let x = (center.x - pivot.x) * scale;
        let y = (center.y - pivot.y) * scale;
        let new_center = Point {
            x: pivot.x + x * cos - y * sin + dx,
            y: pivot.y + x * sin + y * cos + dy,
        };
        if !new_center.x.is_finite() || !new_center.y.is_finite() {
            return Err(invalid("transformed center overflows"));
        }
        let new_scale = number_or(image, "scale", 1.0)? * scale;
        let new_rotation = number_or(image, "rotationDegrees", 0.0)? + rotation;
        if !new_scale.is_finite() || !new_rotation.is_finite() {
            return Err(invalid("transform overflows"));
        }
        // Overlay individual coordinates so point extensions survive.
        updated["center"]["x"] = json!(new_center.x);
        updated["center"]["y"] = json!(new_center.y);
        if scale != 1.0 {
            updated["scale"] = json!(new_scale);
        }
        if rotation != 0.0 {
            updated["rotationDegrees"] = json!(new_rotation);
        }
        validate_image(&updated)?;
        image_aabb(&updated)?;
        replacements.push((id(image)?.to_owned(), updated));
    }
    for (id, image) in replacements {
        transaction.image(scene, &id, Some(image));
    }
    move_markup(scene, &markup_ids, dx, dy, transaction)?;
    Ok(())
}

fn group_markup_ids(
    scene: &Value,
    image_ids: &[String],
    command: &Value,
) -> Result<HashSet<String>, CoreError> {
    let ids: HashSet<_> = image_ids.iter().map(String::as_str).collect();
    let mut bounds: Vec<Rect> = Vec::new();
    for group in scene["groups"].as_array().unwrap() {
        let members = group["imageIds"].as_array().unwrap();
        if flag(group, "positionLocked")
            || members.is_empty()
            || !members.iter().all(|id| ids.contains(id.as_str().unwrap()))
        {
            continue;
        }
        let mut rect: Option<Rect> = None;
        for image in scene["images"]
            .as_array()
            .unwrap()
            .iter()
            .filter(|image| members.contains(&image["id"]))
        {
            let next = image_aabb(image)?;
            rect = Some(rect.map_or(next, |r| r.union(next)));
        }
        if let Some(rect) = rect {
            bounds.push(rect.expanded(12.0));
        }
    }
    let contained = |points: &[Point]| {
        !points.is_empty()
            && bounds
                .iter()
                .any(|rect| points.iter().all(|p| rect.contains(*p)))
    };
    let mut result = HashSet::new();
    for stroke in scene["markupStrokes"].as_array().unwrap() {
        if !flag(stroke, "locked") && contained(&markup_stroke_points(stroke)?) {
            result.insert(id(stroke)?.to_owned());
        }
    }
    for text in scene["markupTexts"].as_array().unwrap() {
        let measured = command
            .get("markupTextSizes")
            .and_then(|sizes| sizes.get(text["id"].as_str().unwrap()))
            .map(|size| {
                Ok::<_, CoreError>(Size {
                    width: crate::model::number(&size["width"], "text width")?,
                    height: crate::model::number(&size["height"], "text height")?,
                })
            })
            .transpose()?;
        if !flag(text, "locked") && contained(&markup_text_corners(text, measured)?) {
            result.insert(id(text)?.to_owned());
        }
    }
    Ok(result)
}

fn move_markup(
    scene: &mut Value,
    ids: &HashSet<String>,
    dx: f64,
    dy: f64,
    transaction: &mut Transaction,
) -> Result<(), CoreError> {
    if ids.is_empty() || dx == 0.0 && dy == 0.0 {
        return Ok(());
    }
    for key in ["markupStrokes", "markupTexts"] {
        let mut markup = scene[key].clone();
        for item in markup.as_array_mut().unwrap() {
            if !ids.contains(item["id"].as_str().unwrap()) || flag(item, "locked") {
                continue;
            }
            let points: Vec<&mut Value> = if key == "markupTexts" {
                vec![&mut item["position"]]
            } else {
                item["points"].as_array_mut().unwrap().iter_mut().collect()
            };
            for point in points {
                let x = point["x"].as_f64().unwrap() + dx;
                let y = point["y"].as_f64().unwrap() + dy;
                if !x.is_finite() || !y.is_finite() {
                    return Err(invalid("markup translation overflows"));
                }
                point["x"] = json!(x);
                point["y"] = json!(y);
            }
        }
        transaction.field(scene, key, Some(markup));
    }
    Ok(())
}
