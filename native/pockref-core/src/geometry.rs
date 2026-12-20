//! World-space geometry. Image rotation uses degrees, markup rotation radians.
use crate::model::{array, flag, id, invalid, number, number_or, validate_point, CoreError};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::HashSet;

pub const TILE_EDGE_PX: u32 = 1024;
pub const MAX_VISIBLE_TILES: usize = 4096;

#[derive(Clone, Copy, Debug, Default, Serialize, Deserialize, PartialEq)]
pub struct Point {
    pub x: f64,
    pub y: f64,
}

impl Point {
    pub fn from_value(value: &Value) -> Result<Self, CoreError> {
        validate_point(value)?;
        Ok(Self {
            x: number(&value["x"], "x")?,
            y: number(&value["y"], "y")?,
        })
    }

    fn rotated(self, angle: f64) -> Self {
        let (s, c) = angle.sin_cos();
        Self {
            x: self.x * c - self.y * s,
            y: self.x * s + self.y * c,
        }
    }

    fn finite(self) -> Result<Self, CoreError> {
        if !self.x.is_finite() || !self.y.is_finite() {
            return Err(invalid("point overflows"));
        }
        Ok(self)
    }
}

#[derive(Clone, Copy, Debug, Default, Serialize, Deserialize, PartialEq)]
pub struct Size {
    pub width: f64,
    pub height: f64,
}

#[derive(Clone, Copy, Debug, Default, Serialize, Deserialize, PartialEq)]
pub struct Rect {
    pub left: f64,
    pub top: f64,
    pub right: f64,
    pub bottom: f64,
}

impl Rect {
    pub fn width(self) -> f64 {
        self.right - self.left
    }
    pub fn height(self) -> f64 {
        self.bottom - self.top
    }
    pub fn center(self) -> Point {
        Point {
            x: self.left / 2.0 + self.right / 2.0,
            y: self.top / 2.0 + self.bottom / 2.0,
        }
    }
    pub fn contains(self, p: Point) -> bool {
        p.x >= self.left && p.x <= self.right && p.y >= self.top && p.y <= self.bottom
    }
    pub fn union(self, other: Self) -> Self {
        Self {
            left: self.left.min(other.left),
            top: self.top.min(other.top),
            right: self.right.max(other.right),
            bottom: self.bottom.max(other.bottom),
        }
    }
    pub fn expanded(self, padding: f64) -> Self {
        Self {
            left: self.left - padding,
            top: self.top - padding,
            right: self.right + padding,
            bottom: self.bottom + padding,
        }
    }
    pub fn translated(self, delta: Point) -> Self {
        Self {
            left: self.left + delta.x,
            top: self.top + delta.y,
            right: self.right + delta.x,
            bottom: self.bottom + delta.y,
        }
    }
    pub fn validate(self) -> Result<Self, CoreError> {
        if [
            self.left,
            self.top,
            self.right,
            self.bottom,
            self.width(),
            self.height(),
        ]
        .iter()
        .any(|v| !v.is_finite())
            || self.right < self.left
            || self.bottom < self.top
        {
            return Err(invalid("rectangle must have finite ordered bounds"));
        }
        Ok(self)
    }
}

struct ImageGeometry {
    center: Point,
    width: f64,
    height: f64,
    radians: f64,
    flip_x: bool,
    flip_y: bool,
}

impl ImageGeometry {
    fn read(image: &Value) -> Result<Self, CoreError> {
        let center = Point::from_value(&image["center"])?;
        let scale = number_or(image, "scale", 1.0)?;
        let width = number(&image["displaySize"]["width"], "displaySize.width")? * scale;
        let height = number(&image["displaySize"]["height"], "displaySize.height")? * scale;
        if scale <= 0.0
            || width <= 0.0
            || height <= 0.0
            || !width.is_finite()
            || !height.is_finite()
        {
            return Err(invalid(
                "image dimensions and scale must be positive and finite",
            ));
        }
        Ok(Self {
            center,
            width,
            height,
            radians: (number_or(image, "rotationDegrees", 0.0)? % 360.0).to_radians(),
            flip_x: flag(image, "flipX"),
            flip_y: flag(image, "flipY"),
        })
    }

    fn local(&self, point: Point) -> Point {
        let mut p = Point {
            x: point.x - self.center.x,
            y: point.y - self.center.y,
        }
        .rotated(-self.radians);
        if self.flip_x {
            p.x = -p.x;
        }
        if self.flip_y {
            p.y = -p.y;
        }
        p
    }

    fn footprint(&self) -> Size {
        let (s, c) = self.radians.sin_cos();
        Size {
            width: c.abs() * self.width + s.abs() * self.height,
            height: s.abs() * self.width + c.abs() * self.height,
        }
    }
}

pub fn image_rotated_footprint(image: &Value) -> Result<Size, CoreError> {
    let fp = ImageGeometry::read(image)?.footprint();
    if !fp.width.is_finite() || !fp.height.is_finite() {
        return Err(invalid("image footprint overflows"));
    }
    Ok(fp)
}

pub fn image_aabb(image: &Value) -> Result<Rect, CoreError> {
    let geometry = ImageGeometry::read(image)?;
    let fp = geometry.footprint();
    Rect {
        left: geometry.center.x - fp.width / 2.0,
        top: geometry.center.y - fp.height / 2.0,
        right: geometry.center.x + fp.width / 2.0,
        bottom: geometry.center.y + fp.height / 2.0,
    }
    .validate()
}

pub fn images_bounds(images: &[Value]) -> Result<Option<Rect>, CoreError> {
    let mut bounds: Option<Rect> = None;
    for image in images {
        let rect = image_aabb(image)?;
        bounds = Some(bounds.map_or(rect, |b| b.union(rect)));
    }
    Ok(bounds)
}

pub fn scene_bounds(scene: &Value) -> Result<Option<Rect>, CoreError> {
    images_bounds(array(&scene["images"], "images")?)
}

/// Front-to-back IDs. Locked images remain selectable, matching Kotlin.
pub fn hit_test(scene: &Value, point: Point, inset: f64) -> Result<Vec<String>, CoreError> {
    point.finite()?;
    if !inset.is_finite() || inset < 0.0 {
        return Err(invalid("hit inset must be finite and nonnegative"));
    }
    let editing = scene.get("editingGroupId").and_then(Value::as_str);
    let allowed: Option<HashSet<&str>> = editing.map(|editing_id| {
        scene["groups"]
            .as_array()
            .into_iter()
            .flatten()
            .find(|g| g["id"] == editing_id)
            .and_then(|g| g["imageIds"].as_array())
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
            .collect()
    });
    let mut hits = Vec::new();
    for (index, image) in array(&scene["images"], "images")?.iter().enumerate() {
        let image_id = id(image)?;
        if allowed.as_ref().is_some_and(|ids| !ids.contains(image_id)) {
            continue;
        }
        let geometry = ImageGeometry::read(image)?;
        let local = geometry.local(point);
        let half_w = geometry.width / 2.0 - inset;
        let half_h = geometry.height / 2.0 - inset;
        if half_w > 0.0 && half_h > 0.0 && local.x.abs() <= half_w && local.y.abs() <= half_h {
            hits.push((
                image["zIndex"].as_i64().unwrap_or(0),
                index,
                image_id.to_owned(),
            ));
        }
    }
    // Stable ordering preserves Kotlin's first-image tie break for equal zIndex.
    hits.sort_by(|a, b| b.0.cmp(&a.0).then(a.1.cmp(&b.1)));
    Ok(hits.into_iter().map(|(_, _, id)| id).collect())
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq, Hash)]
#[serde(rename_all = "camelCase")]
pub struct TileRequest {
    pub image_id: String,
    pub column: u32,
    pub row: u32,
    pub source_left: u32,
    pub source_top: u32,
    pub source_width: u32,
    pub source_height: u32,
}

pub fn visible_tiles(image: &Value, viewport: Rect) -> Result<Vec<TileRequest>, CoreError> {
    visible_tiles_with_options(image, viewport, TILE_EDGE_PX, MAX_VISIBLE_TILES)
}

/// Clip in image space before mapping the visible crop to source pixels.
/// This also handles mirrored asymmetric crops and viewports beyond the image.
pub fn visible_tiles_with_options(
    image: &Value,
    viewport: Rect,
    tile_edge: u32,
    max_tiles: usize,
) -> Result<Vec<TileRequest>, CoreError> {
    viewport.validate()?;
    if tile_edge == 0 {
        return Err(invalid("tile edge must be positive"));
    }
    let geometry = ImageGeometry::read(image)?;
    let width = image["intrinsicWidth"]
        .as_u64()
        .filter(|n| *n > 0 && *n <= i32::MAX as u64)
        .ok_or_else(|| invalid("invalid intrinsicWidth"))? as u32;
    let height = image["intrinsicHeight"]
        .as_u64()
        .filter(|n| *n > 0 && *n <= i32::MAX as u64)
        .ok_or_else(|| invalid("invalid intrinsicHeight"))? as u32;
    let image_id = id(image)?;
    if viewport.width() == 0.0 || viewport.height() == 0.0 {
        return Ok(Vec::new());
    }
    let crop = match image.get("cropRect").filter(|v| !v.is_null()) {
        Some(crop) => Rect {
            left: number(&crop["left"], "crop.left")?,
            top: number(&crop["top"], "crop.top")?,
            right: number(&crop["right"], "crop.right")?,
            bottom: number(&crop["bottom"], "crop.bottom")?,
        }
        .validate()?,
        None => Rect {
            left: 0.0,
            top: 0.0,
            right: 1.0,
            bottom: 1.0,
        },
    };
    if crop.left < 0.0
        || crop.top < 0.0
        || crop.right > 1.0
        || crop.bottom > 1.0
        || crop.width() == 0.0
        || crop.height() == 0.0
    {
        return Err(invalid("invalid normalized crop"));
    }
    let mut polygon: Vec<_> = [
        (viewport.left, viewport.top),
        (viewport.right, viewport.top),
        (viewport.right, viewport.bottom),
        (viewport.left, viewport.bottom),
    ]
    .into_iter()
    .map(|(x, y)| {
        let local = geometry.local(Point { x, y });
        Point {
            x: local.x / geometry.width + 0.5,
            y: local.y / geometry.height + 0.5,
        }
    })
    .collect();
    for boundary in 0..4 {
        polygon = clip_unit_polygon(&polygon, boundary);
    }
    if polygon.len() < 3 {
        return Ok(Vec::new());
    }
    let mut source = Rect {
        left: f64::INFINITY,
        top: f64::INFINITY,
        right: f64::NEG_INFINITY,
        bottom: f64::NEG_INFINITY,
    };
    for point in polygon {
        let x = (crop.left + point.x.clamp(0.0, 1.0) * crop.width()) * width as f64;
        let y = (crop.top + point.y.clamp(0.0, 1.0) * crop.height()) * height as f64;
        source.left = source.left.min(x);
        source.right = source.right.max(x);
        source.top = source.top.min(y);
        source.bottom = source.bottom.max(y);
    }
    if source.width() <= 1e-9 || source.height() <= 1e-9 {
        return Ok(Vec::new());
    }
    let first_column =
        (pixel_roundoff(source.left).floor().max(0.0) as u32).min(width - 1) / tile_edge;
    let last_column = (pixel_roundoff(source.right)
        .ceil()
        .min(width as f64)
        .max(1.0) as u32
        - 1)
        / tile_edge;
    let first_row =
        (pixel_roundoff(source.top).floor().max(0.0) as u32).min(height - 1) / tile_edge;
    let last_row = (pixel_roundoff(source.bottom)
        .ceil()
        .min(height as f64)
        .max(1.0) as u32
        - 1)
        / tile_edge;
    let count = (last_column - first_column + 1) as u64 * (last_row - first_row + 1) as u64;
    if count > max_tiles as u64 {
        return Err(CoreError::Unsupported(format!(
            "visible tile count {count} exceeds limit {max_tiles}"
        )));
    }
    let mut result = Vec::with_capacity(count as usize);
    for row in first_row..=last_row {
        for column in first_column..=last_column {
            let source_left = column * tile_edge;
            let source_top = row * tile_edge;
            result.push(TileRequest {
                image_id: image_id.to_owned(),
                column,
                row,
                source_left,
                source_top,
                source_width: tile_edge.min(width - source_left),
                source_height: tile_edge.min(height - source_top),
            });
        }
    }
    let center = source.center();
    let distance = |tile: &TileRequest| {
        let x = tile.source_left as f64 + tile.source_width as f64 / 2.0 - center.x;
        let y = tile.source_top as f64 + tile.source_height as f64 / 2.0 - center.y;
        x * x + y * y
    };
    result.sort_by(|a, b| distance(a).total_cmp(&distance(b)));
    Ok(result)
}

fn pixel_roundoff(value: f64) -> f64 {
    if (value - value.round()).abs() < 1e-7 {
        value.round()
    } else {
        value
    }
}

fn clip_unit_polygon(points: &[Point], boundary: usize) -> Vec<Point> {
    let signed_distance = |p: Point| match boundary {
        0 => p.x,
        1 => 1.0 - p.x,
        2 => p.y,
        _ => 1.0 - p.y,
    };
    let mut result = Vec::new();
    let Some(mut previous) = points.last().copied() else {
        return result;
    };
    let mut before = signed_distance(previous);
    for &current in points {
        let after = signed_distance(current);
        if (before >= 0.0) != (after >= 0.0) {
            let ratio = before / (before - after);
            result.push(Point {
                x: previous.x + (current.x - previous.x) * ratio,
                y: previous.y + (current.y - previous.y) * ratio,
            });
        }
        if after >= 0.0 {
            result.push(current);
        }
        previous = current;
        before = after;
    }
    result
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum AlignMode {
    Top,
    Bottom,
    Left,
    Right,
    Width,
    Height,
    Max,
    Min,
}

/// Edge alignment packs along the perpendicular axis. Size alignment follows
/// Kotlin's minimum-width/height and common longest-side rules.
pub fn align_images(images: &[Value], mode: AlignMode, gap: f64) -> Result<Vec<Value>, CoreError> {
    if !gap.is_finite() || gap < 0.0 {
        return Err(invalid("gap must be finite and nonnegative"));
    }
    let Some(bounds) = images_bounds(images)? else {
        return Ok(Vec::new());
    };
    if images.len() < 2 {
        return Ok(images.to_vec());
    }
    let mut entries: Vec<_> = images
        .iter()
        .map(|image| Ok((image.clone(), image_aabb(image)?)))
        .collect::<Result<_, CoreError>>()?;
    let horizontal = matches!(mode, AlignMode::Top | AlignMode::Bottom | AlignMode::Width);
    if matches!(
        mode,
        AlignMode::Top | AlignMode::Bottom | AlignMode::Left | AlignMode::Right
    ) {
        entries.sort_by(|(a, ab), (b, bb)| {
            let a_center = ab.center();
            let b_center = bb.center();
            let (a_primary, b_primary, a_secondary, b_secondary, a_third, b_third) = if horizontal {
                (
                    ab.left, bb.left, a_center.x, b_center.x, a_center.y, b_center.y,
                )
            } else {
                (
                    ab.top, bb.top, a_center.y, b_center.y, a_center.x, b_center.x,
                )
            };
            a_primary
                .total_cmp(&b_primary)
                .then(a_secondary.total_cmp(&b_secondary))
                .then(a_third.total_cmp(&b_third))
                .then(
                    a["zIndex"]
                        .as_i64()
                        .unwrap_or(0)
                        .cmp(&b["zIndex"].as_i64().unwrap_or(0)),
                )
                .then(a["id"].as_str().cmp(&b["id"].as_str()))
        });
    }
    let target = match mode {
        AlignMode::Width => entries
            .iter()
            .map(|(_, b)| b.width())
            .fold(f64::INFINITY, f64::min),
        AlignMode::Height => entries
            .iter()
            .map(|(_, b)| b.height())
            .fold(f64::INFINITY, f64::min),
        AlignMode::Max => entries
            .iter()
            .map(|(_, b)| b.width().max(b.height()))
            .fold(0.0, f64::max),
        AlignMode::Min => entries
            .iter()
            .map(|(_, b)| b.width().max(b.height()))
            .fold(f64::INFINITY, f64::min),
        _ => 0.0,
    };
    let mut cursor = if horizontal { bounds.left } else { bounds.top };
    let mut result = Vec::with_capacity(images.len());
    for (mut image, original) in entries {
        let factor = match mode {
            AlignMode::Width => target / original.width(),
            AlignMode::Height => target / original.height(),
            AlignMode::Max | AlignMode::Min => target / original.width().max(original.height()),
            _ => 1.0,
        };
        let scale = number_or(&image, "scale", 1.0)? * factor;
        image["scale"] = json!(scale);
        // Android computes placement from the requested footprint before
        // clamping the stored MAX/MIN scale. Retain that legacy placement.
        let fp = image_rotated_footprint(&image)?;
        if matches!(mode, AlignMode::Max | AlignMode::Min) {
            image["scale"] = json!(scale.clamp(0.2, 5.0));
        }
        let center = if horizontal {
            Point {
                x: cursor + fp.width / 2.0,
                y: if mode == AlignMode::Bottom {
                    bounds.bottom - fp.height / 2.0
                } else {
                    bounds.top + fp.height / 2.0
                },
            }
        } else {
            Point {
                x: if mode == AlignMode::Right {
                    bounds.right - fp.width / 2.0
                } else {
                    bounds.left + fp.width / 2.0
                },
                y: cursor + fp.height / 2.0,
            }
        }
        .finite()?;
        image["center"]["x"] = json!(center.x);
        image["center"]["y"] = json!(center.y);
        cursor += if horizontal {
            fp.width + gap
        } else {
            fp.height + gap
        };
        result.push(image);
    }
    Ok(result)
}

/// Row scanning preserves input order and scales. Each row is horizontally
/// centered and the complete layout is vertically centered on the origin.
pub fn row_pack(images: &[Value], max_row_width: f64, gap: f64) -> Result<Vec<Value>, CoreError> {
    if !max_row_width.is_finite() || !gap.is_finite() {
        return Err(invalid("layout dimensions must be finite"));
    }
    if images.is_empty() {
        return Ok(Vec::new());
    }
    let gap = gap.max(0.0);
    let footprints: Vec<_> = images
        .iter()
        .map(image_rotated_footprint)
        .collect::<Result<_, _>>()?;
    let available = footprints
        .iter()
        .map(|fp| fp.width)
        .fold(max_row_width.max(1.0), f64::max);
    let mut rows: Vec<(usize, usize, f64, f64)> = Vec::new();
    let mut start = 0;
    let mut width = 0.0_f64;
    let mut height = 0.0_f64;
    for (index, fp) in footprints.iter().enumerate() {
        let next = if index == start {
            fp.width
        } else {
            width + gap + fp.width
        };
        if index > start && next > available {
            rows.push((start, index, width, height));
            start = index;
            width = fp.width;
            height = fp.height;
        } else {
            width = next;
            height = height.max(fp.height);
        }
    }
    rows.push((start, images.len(), width, height));
    let total_height = rows.iter().map(|r| r.3).sum::<f64>() + gap * (rows.len() - 1) as f64;
    let mut y = -total_height / 2.0;
    let mut result = Vec::with_capacity(images.len());
    for (start, end, width, height) in rows {
        let mut x = -width / 2.0;
        for index in start..end {
            let mut image = images[index].clone();
            let center = Point {
                x: x + footprints[index].width / 2.0,
                y: y + height / 2.0,
            }
            .finite()?;
            image["center"]["x"] = json!(center.x);
            image["center"]["y"] = json!(center.y);
            result.push(image);
            x += footprints[index].width + gap;
        }
        y += height + gap;
    }
    Ok(result)
}

/// Android's equal-height justified rows. The optional bottom is the bounds
/// of nonselected images. Its legacy offset and scaled gaps are intentional.
pub fn auto_layout(
    images: &[Value],
    viewport: Size,
    gap: f64,
    edge_padding: f64,
    existing_bottom: Option<f64>,
) -> Result<Vec<Value>, CoreError> {
    validate_layout(viewport, gap, edge_padding)?;
    if existing_bottom.is_some_and(|v| !v.is_finite()) {
        return Err(invalid("existing bottom must be finite"));
    }
    let width = viewport.width - edge_padding * 2.0;
    let height = viewport.height - edge_padding * 2.0;
    if width <= 0.0 || height <= 0.0 {
        return Err(invalid("viewport must exceed the layout padding"));
    }
    let mut sorted = images.to_vec();
    sorted.sort_by_key(|image| image["zIndex"].as_i64().unwrap_or(0));
    if sorted.is_empty() {
        return Ok(sorted);
    }
    let base: Vec<_> = sorted
        .iter()
        .map(|image| {
            let mut base = image.clone();
            base["scale"] = json!(1.0);
            image_rotated_footprint(&base)
        })
        .collect::<Result<_, _>>()?;
    if sorted.len() == 1 {
        let scale = (width / base[0].width).min(height / base[0].height);
        let center = Point {
            x: 0.0,
            y: existing_bottom.map_or(0.0, |bottom| bottom + gap + base[0].height * scale / 2.0),
        };
        write_layout_pose(&mut sorted[0], center, scale)?;
        return Ok(sorted);
    }
    let aspects: Vec<_> = sorted
        .iter()
        .map(image_rotated_footprint)
        .collect::<Result<Vec<_>, _>>()?
        .iter()
        .map(|fp| fp.width / fp.height)
        .collect();
    let target = (height * width / aspects.iter().sum::<f64>())
        .sqrt()
        .clamp(height / sorted.len() as f64, height * 0.8);
    let mut rows = Vec::new();
    let mut index = 0;
    while index < sorted.len() {
        let start = index;
        let mut aspect = 0.0;
        while index < sorted.len() {
            let next = aspect + aspects[index];
            if index > start && next * target + (index - start) as f64 * gap > width {
                break;
            }
            aspect = next;
            index += 1;
        }
        let row_height = if index == sorted.len() {
            target
        } else if index == start + 1 {
            target.min(width / aspects[start])
        } else {
            ((width - (index - start - 1) as f64 * gap) / aspect).min(height * 0.8)
        };
        rows.push((start, index, row_height));
    }
    let grid_height = rows.iter().map(|row| row.2).sum::<f64>() + (rows.len() - 1) as f64 * gap;
    let global_scale = if grid_height > height {
        height / grid_height
    } else {
        1.0
    };
    let mut y = existing_bottom.map_or(-grid_height * global_scale / 2.0, |bottom| {
        bottom + gap + grid_height * global_scale / 2.0
    });
    for (start, end, row_height) in rows {
        let scaled_gap = gap * global_scale;
        let row_width = aspects[start..end]
            .iter()
            .map(|a| a * row_height)
            .sum::<f64>()
            * global_scale
            + (end - start - 1) as f64 * scaled_gap;
        let mut x = -row_width / 2.0;
        for index in start..end {
            let cell_width = aspects[index] * row_height * global_scale;
            let cell_height = row_height * global_scale;
            write_layout_pose(
                &mut sorted[index],
                Point {
                    x: x + cell_width / 2.0,
                    y: y + cell_height / 2.0,
                },
                cell_height / base[index].height,
            )?;
            x += cell_width + scaled_gap;
        }
        y += row_height * global_scale + scaled_gap;
    }
    Ok(sorted)
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct LayoutPlacement {
    pub center: Point,
    pub scale_factor: f64,
}

/// Group-aware layout receives already selected and locked-filtered units.
/// Host-owned membership, padding and per-member scale limits stay explicit.
pub fn layout_grid(
    bounds: &[Rect],
    viewport: Size,
    gap: f64,
    edge_padding: f64,
) -> Result<Vec<LayoutPlacement>, CoreError> {
    validate_layout(viewport, gap, edge_padding)?;
    if bounds.is_empty() {
        return Ok(Vec::new());
    }
    for bounds in bounds {
        bounds.validate()?;
    }
    let width = (viewport.width - edge_padding * 2.0).max(1.0);
    let height = (viewport.height - edge_padding * 2.0).max(1.0);
    let columns = (bounds.len() as f64).sqrt().ceil() as usize;
    let rows = bounds.len().div_ceil(columns);
    let cell_width = ((width - gap * (columns - 1) as f64) / columns as f64).max(1.0);
    let cell_height = ((height - gap * (rows - 1) as f64) / rows as f64).max(1.0);
    let origin_x = -(columns as f64 * cell_width + (columns - 1) as f64 * gap) / 2.0;
    let origin_y = -(rows as f64 * cell_height + (rows - 1) as f64 * gap) / 2.0;
    bounds
        .iter()
        .enumerate()
        .map(|(index, bounds)| {
            let center = Point {
                x: origin_x + (index % columns) as f64 * (cell_width + gap) + cell_width / 2.0,
                y: origin_y + (index / columns) as f64 * (cell_height + gap) + cell_height / 2.0,
            }
            .finite()?;
            let scale_factor =
                (cell_width / bounds.width().max(1.0)).min(cell_height / bounds.height().max(1.0));
            Ok(LayoutPlacement {
                center,
                scale_factor,
            })
        })
        .collect()
}

fn validate_layout(viewport: Size, gap: f64, padding: f64) -> Result<(), CoreError> {
    if !viewport.width.is_finite()
        || !viewport.height.is_finite()
        || viewport.width <= 0.0
        || viewport.height <= 0.0
        || !gap.is_finite()
        || gap < 0.0
        || !padding.is_finite()
        || padding < 0.0
    {
        return Err(invalid(
            "layout dimensions must be finite, positive with nonnegative spacing",
        ));
    }
    Ok(())
}

fn write_layout_pose(image: &mut Value, center: Point, scale: f64) -> Result<(), CoreError> {
    center.finite()?;
    if !scale.is_finite() || scale <= 0.0 {
        return Err(invalid("layout scale overflows"));
    }
    image["center"]["x"] = json!(center.x);
    image["center"]["y"] = json!(center.y);
    image["scale"] = json!(scale);
    Ok(())
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum SnapKind {
    Edge,
    Center,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SnapAxis {
    pub source_image_id: String,
    pub target_image_id: String,
    pub kind: SnapKind,
    pub moving_edge: String,
    pub target_edge: String,
    pub target_edge_world: f64,
    pub distance_world: f64,
    pub adjusted_delta: f64,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SnapResult {
    pub dx: f64,
    pub dy: f64,
    pub x: Option<SnapAxis>,
    pub y: Option<SnapAxis>,
}

pub fn snap(
    scene: &Value,
    ids: &[String],
    delta: Point,
    threshold: f64,
) -> Result<SnapResult, CoreError> {
    delta.finite()?;
    if !threshold.is_finite() {
        return Err(invalid("snap threshold must be finite"));
    }
    let ids: HashSet<_> = ids.iter().map(String::as_str).collect();
    let mut moving = Vec::new();
    let mut targets = Vec::new();
    for image in array(&scene["images"], "images")? {
        let item = (image, image_aabb(image)?);
        if ids.contains(id(image)?) {
            moving.push(item);
        } else {
            targets.push(item);
        }
    }
    let mut result = SnapResult {
        dx: delta.x,
        dy: delta.y,
        x: None,
        y: None,
    };
    if moving.is_empty() || threshold <= 0.0 {
        return Ok(result);
    }
    let bounds = moving
        .iter()
        .skip(1)
        .fold(moving[0].1, |acc, (_, b)| acc.union(*b))
        .translated(delta)
        .validate()?;
    for (target, target_bounds) in targets {
        for horizontal in [true, false] {
            let overlap = if horizontal {
                bounds.top < target_bounds.bottom && target_bounds.top < bounds.bottom
            } else {
                bounds.left < target_bounds.right && target_bounds.left < bounds.right
            };
            if !overlap {
                continue;
            }
            let best = if horizontal {
                &mut result.x
            } else {
                &mut result.y
            };
            let movement = if horizontal { delta.x } else { delta.y };
            for source_far in [false, true] {
                for target_far in [false, true] {
                    let edge = |b: Rect, far: bool| match (horizontal, far) {
                        (true, false) => b.left,
                        (true, true) => b.right,
                        (false, false) => b.top,
                        (false, true) => b.bottom,
                    };
                    let target_edge = edge(target_bounds, target_far);
                    let Some((source, source_bounds)) = moving.iter().min_by(|(_, a), (_, b)| {
                        (edge(*a, source_far) + movement - target_edge)
                            .abs()
                            .total_cmp(&(edge(*b, source_far) + movement - target_edge).abs())
                    }) else {
                        continue;
                    };
                    let distance =
                        (edge(*source_bounds, source_far) + movement - target_edge).abs();
                    if distance <= threshold
                        && best.as_ref().is_none_or(|b| distance < b.distance_world)
                    {
                        let label = |far| {
                            match (horizontal, far) {
                                (true, false) => "left",
                                (true, true) => "right",
                                (false, false) => "top",
                                (false, true) => "bottom",
                            }
                            .to_owned()
                        };
                        *best = Some(SnapAxis {
                            source_image_id: id(source)?.to_owned(),
                            target_image_id: id(target)?.to_owned(),
                            kind: SnapKind::Edge,
                            moving_edge: label(source_far),
                            target_edge: label(target_far),
                            target_edge_world: target_edge,
                            distance_world: distance,
                            adjusted_delta: target_edge - edge(*source_bounds, source_far),
                        });
                    }
                }
            }
            let center = if horizontal {
                bounds.center().x
            } else {
                bounds.center().y
            };
            let target_center = if horizontal {
                target_bounds.center().x
            } else {
                target_bounds.center().y
            };
            let distance = (center - target_center).abs();
            if distance <= threshold && best.as_ref().is_none_or(|b| distance < b.distance_world) {
                // Kotlin probes the AABB midpoint and applies the member-center mean.
                let mean = moving
                    .iter()
                    .map(|(_, b)| {
                        if horizontal {
                            b.center().x
                        } else {
                            b.center().y
                        }
                    })
                    .map(|v| v / moving.len() as f64)
                    .sum::<f64>();
                *best = Some(SnapAxis {
                    source_image_id: id(moving[0].0)?.to_owned(),
                    target_image_id: id(target)?.to_owned(),
                    kind: SnapKind::Center,
                    moving_edge: "center".into(),
                    target_edge: "center".into(),
                    target_edge_world: target_center,
                    distance_world: distance,
                    adjusted_delta: target_center - mean,
                });
            }
        }
    }
    if let Some(x) = &result.x {
        result.dx = x.adjusted_delta;
    }
    if let Some(y) = &result.y {
        result.dy = y.adjusted_delta;
    }
    Point {
        x: result.dx,
        y: result.dy,
    }
    .finite()?;
    Ok(result)
}

/// Font layout belongs to the host. Supply its measured size for unboxed text.
pub fn markup_text_corners(
    text: &Value,
    measured_size: Option<Size>,
) -> Result<Vec<Point>, CoreError> {
    if text["text"].as_str().is_none_or(str::is_empty) {
        return Ok(Vec::new());
    }
    let size = match text.get("boxSize").filter(|v| !v.is_null()) {
        Some(size) => Size {
            width: number(&size["width"], "box width")?
                .clamp(1.0, 100_000.0)
                .trunc(),
            height: number(&size["height"], "box height")?,
        },
        None => match measured_size {
            Some(size) => size,
            None => return Ok(Vec::new()),
        },
    };
    if !size.width.is_finite()
        || !size.height.is_finite()
        || size.width <= 0.0
        || size.height <= 0.0
    {
        return Err(invalid("invalid measured text size"));
    }
    let center = Point::from_value(&text["position"])?;
    let rotation = number_or(text, "rotation", 0.0)?;
    [(-1.0, -1.0), (1.0, -1.0), (1.0, 1.0), (-1.0, 1.0)]
        .into_iter()
        .map(|(x, y)| {
            let local = Point {
                x: x * size.width / 2.0,
                y: y * size.height / 2.0,
            }
            .rotated(rotation);
            Point {
                x: center.x + local.x,
                y: center.y + local.y,
            }
            .finite()
        })
        .collect()
}

pub fn markup_stroke_points(stroke: &Value) -> Result<Vec<Point>, CoreError> {
    let points: Vec<_> = array(&stroke["points"], "stroke points")?
        .iter()
        .map(Point::from_value)
        .collect::<Result<_, _>>()?;
    let kind = stroke["kind"].as_str().unwrap_or("pen");
    if points.is_empty() || points.len() == 1 && !matches!(kind, "pen" | "highlighter") {
        return Ok(Vec::new());
    }
    let center = Point {
        x: points.iter().map(|p| p.x).fold(f64::INFINITY, f64::min) / 2.0
            + points.iter().map(|p| p.x).fold(f64::NEG_INFINITY, f64::max) / 2.0,
        y: points.iter().map(|p| p.y).fold(f64::INFINITY, f64::min) / 2.0
            + points.iter().map(|p| p.y).fold(f64::NEG_INFINITY, f64::max) / 2.0,
    };
    let a = points[0];
    let b = points[points.len() - 1];
    let mut geometry = match kind {
        "rectangle" if points.len() < 5 => {
            vec![a, Point { x: b.x, y: a.y }, b, Point { x: a.x, y: b.y }]
        }
        "ellipse" if points.len() < 8 => (0..=96)
            .map(|index| {
                let angle = index as f64 * std::f64::consts::TAU / 96.0;
                Point {
                    x: center.x + (b.x - a.x).abs() / 2.0 * angle.cos(),
                    y: center.y + (b.y - a.y).abs() / 2.0 * angle.sin(),
                }
            })
            .collect(),
        "arrow" => {
            let length = (b.x - a.x).hypot(b.y - a.y);
            let mut result = vec![a, b];
            if length >= 0.001 {
                let head = (number_or(stroke, "lineWidth", 4.0)? * 4.0)
                    .max(length * 0.12)
                    .min(length * 0.4);
                let unit = Point {
                    x: (b.x - a.x) / length,
                    y: (b.y - a.y) / length,
                };
                for sign in [-1.0, 1.0] {
                    result.push(Point {
                        x: b.x - unit.x * head - unit.y * head * 0.5 * sign,
                        y: b.y - unit.y * head + unit.x * head * 0.5 * sign,
                    });
                }
            }
            result
        }
        "line" => vec![a, b],
        _ => points,
    };
    let rotation = number_or(stroke, "rotation", 0.0)?;
    for point in &mut geometry {
        let local = Point {
            x: point.x - center.x,
            y: point.y - center.y,
        }
        .rotated(rotation);
        *point = Point {
            x: center.x + local.x,
            y: center.y + local.y,
        }
        .finite()?;
    }
    Ok(geometry)
}
