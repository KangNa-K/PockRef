use super::{failure, guarded, NativeRect, NativeResult};
use std::collections::HashSet;

const MAX_SNAP_IMAGES: usize = 4096;

/// Android's Float compatibility layer preserves canvas rounding, first-wins
/// ties, and closest-center highlight-source selection using rendered AABBs.
#[derive(Clone, Debug, uniffi::Record)]
pub struct NativeSnapImage {
    pub image_id: String,
    pub center_x: f32,
    pub center_y: f32,
    pub bounds: NativeRect,
}

#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct NativeSnapAxis {
    pub source_image_id: String,
    pub target_image_id: String,
    pub is_center: bool,
    pub moving_far: bool,
    pub target_far: bool,
    pub moving_edge_world: f32,
    pub target_edge_world: f32,
    pub distance_world: f32,
}

#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct NativeSnapProximity {
    pub target_image_id: String,
    pub distance_world: f32,
}

#[derive(Clone, Debug, uniffi::Record)]
pub struct NativeSnapEvaluation {
    pub delta_x: f32,
    pub delta_y: f32,
    pub axis_x: Option<NativeSnapAxis>,
    pub axis_y: Option<NativeSnapAxis>,
    pub group_bounds: Option<NativeRect>,
    pub is_corner_snap: bool,
    pub proximity: Option<NativeSnapProximity>,
}

fn valid_bounds(b: NativeRect) -> bool {
    [b.left, b.top, b.right, b.bottom]
        .iter()
        .all(|v| v.is_finite())
        && b.left <= b.right
        && b.top <= b.bottom
}

fn translated(b: NativeRect, dx: f32, dy: f32) -> NativeRect {
    NativeRect {
        left: b.left + dx,
        top: b.top + dy,
        right: b.right + dx,
        bottom: b.bottom + dy,
    }
}

fn edge(b: NativeRect, horizontal: bool, far: bool) -> f32 {
    match (horizontal, far) {
        (true, false) => b.left,
        (true, true) => b.right,
        (false, false) => b.top,
        (false, true) => b.bottom,
    }
}

fn center(image: &NativeSnapImage, horizontal: bool) -> f32 {
    if horizontal {
        image.center_x
    } else {
        image.center_y
    }
}

fn closer(best: &Option<NativeSnapAxis>, distance: f32) -> bool {
    best.as_ref()
        .is_none_or(|axis| distance < axis.distance_world)
}

/// One read-only query supplies both consumers in the drag intent state machine.
/// All state belongs to this call, independently of SceneEngine edit batching.
#[uniffi::export]
pub fn geometry_snap(
    images: Vec<NativeSnapImage>,
    drag_ids: Vec<String>,
    delta_x: f32,
    delta_y: f32,
    threshold: f32,
) -> NativeResult<NativeSnapEvaluation> {
    guarded(|| evaluate(&images, &drag_ids, delta_x, delta_y, threshold))
}

fn evaluate(
    images: &[NativeSnapImage],
    drag_ids: &[String],
    delta_x: f32,
    delta_y: f32,
    threshold: f32,
) -> NativeResult<NativeSnapEvaluation> {
    if images.len() > MAX_SNAP_IMAGES || drag_ids.len() > MAX_SNAP_IMAGES {
        return Err(failure(413, "Snap image count exceeds 4096"));
    }
    if ![delta_x, delta_y, threshold].iter().all(|v| v.is_finite()) {
        return Err(failure(422, "Snap delta and threshold must be finite"));
    }
    let mut ids = HashSet::new();
    for image in images {
        if image.image_id.is_empty()
            || image.image_id.len() > 1024
            || !ids.insert(image.image_id.as_str())
            || !valid_bounds(image.bounds)
            || !image.center_x.is_finite()
            || !image.center_y.is_finite()
        {
            return Err(failure(422, "Invalid or duplicate snap image"));
        }
    }
    let drag_ids: HashSet<_> = drag_ids.iter().map(String::as_str).collect();
    let mut result = NativeSnapEvaluation {
        delta_x,
        delta_y,
        axis_x: None,
        axis_y: None,
        group_bounds: None,
        is_corner_snap: false,
        proximity: None,
    };
    if drag_ids.is_empty() || images.len() <= drag_ids.len() {
        return Ok(result);
    }
    let (moving, targets): (Vec<_>, Vec<_>) = images
        .iter()
        .partition(|image| drag_ids.contains(image.image_id.as_str()));
    let Some(first) = moving.first() else {
        return Ok(result);
    };
    let mut group = translated(first.bounds, delta_x, delta_y);
    for image in moving.iter().skip(1) {
        let b = translated(image.bounds, delta_x, delta_y);
        group.left = group.left.min(b.left);
        group.top = group.top.min(b.top);
        group.right = group.right.max(b.right);
        group.bottom = group.bottom.max(b.bottom);
    }
    if !valid_bounds(group) {
        return Err(failure(422, "Snap group exceeds Float range"));
    }
    let mut adjusted = [delta_x, delta_y];
    for target in targets {
        let tb = target.bounds;
        for horizontal in [true, false] {
            let overlap = if horizontal {
                group.top < tb.bottom && tb.top < group.bottom
            } else {
                group.left < tb.right && tb.left < group.right
            };
            if !overlap {
                continue;
            }
            let best = if horizontal {
                &mut result.axis_x
            } else {
                &mut result.axis_y
            };
            let index = usize::from(!horizontal);
            let movement = if horizontal { delta_x } else { delta_y };
            // Source order and strict comparison preserve Kotlin's first-wins ties.
            for moving_far in [false, true] {
                for target_far in [false, true] {
                    let target_edge = edge(tb, horizontal, target_far);
                    let mut distance = f32::INFINITY;
                    let mut source = None;
                    for image in &moving {
                        let d = ((edge(image.bounds, horizontal, moving_far) + movement)
                            - target_edge)
                            .abs();
                        if d < distance {
                            distance = d;
                            source = Some(*image);
                        }
                    }
                    let Some(source) = source else { continue };
                    if result
                        .proximity
                        .as_ref()
                        .is_none_or(|p| distance < p.distance_world)
                    {
                        result.proximity = Some(NativeSnapProximity {
                            target_image_id: target.image_id.clone(),
                            distance_world: distance,
                        });
                    }
                    if threshold > 0.0 && distance <= threshold && closer(best, distance) {
                        *best = Some(NativeSnapAxis {
                            source_image_id: source.image_id.clone(),
                            target_image_id: target.image_id.clone(),
                            is_center: false,
                            moving_far,
                            target_far,
                            moving_edge_world: edge(group, horizontal, moving_far),
                            target_edge_world: target_edge,
                            distance_world: distance,
                        });
                        adjusted[index] = target_edge - edge(source.bounds, horizontal, moving_far);
                    }
                }
            }
            let group_center =
                (edge(group, horizontal, false) + edge(group, horizontal, true)) / 2.0;
            let target_center = center(target, horizontal);
            let distance = (group_center - target_center).abs();
            if threshold <= 0.0
                || distance > threshold
                || !distance.is_finite()
                || !closer(best, distance)
            {
                continue;
            }
            let probe = group_center - movement;
            let mut source = *first;
            let mut source_distance = (center(source, horizontal) - probe).abs();
            for image in moving.iter().skip(1) {
                let d = (center(image, horizontal) - probe).abs();
                if d < source_distance {
                    source = *image;
                    source_distance = d;
                }
            }
            // Kotlin average() sums in Double, then rounds the mean to Float.
            let mean = (moving
                .iter()
                .fold(0.0, |sum, image| sum + f64::from(center(image, horizontal)))
                / moving.len() as f64) as f32;
            *best = Some(NativeSnapAxis {
                source_image_id: source.image_id.clone(),
                target_image_id: target.image_id.clone(),
                is_center: true,
                moving_far: false,
                target_far: false,
                moving_edge_world: edge(group, horizontal, false),
                target_edge_world: target_center,
                distance_world: distance,
            });
            adjusted[index] = target_center - mean;
        }
    }
    if result.axis_x.is_some() || result.axis_y.is_some() {
        result.delta_x = adjusted[0];
        result.delta_y = adjusted[1];
        let bounds = translated(group, adjusted[0] - delta_x, adjusted[1] - delta_y);
        if !valid_bounds(bounds) {
            return Err(failure(422, "Snap result exceeds Float range"));
        }
        result.group_bounds = Some(bounds);
        if let (Some(x), Some(y)) = (&result.axis_x, &result.axis_y) {
            result.is_corner_snap = !x.is_center
                && !y.is_center
                && x.target_image_id == y.target_image_id
                && x.moving_far == x.target_far
                && y.moving_far == y.target_far;
        }
    }
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn image(id: &str, x: f32, y: f32, width: f32, height: f32) -> NativeSnapImage {
        NativeSnapImage {
            image_id: id.into(),
            center_x: x,
            center_y: y,
            bounds: NativeRect {
                left: x - width / 2.0,
                top: y - height / 2.0,
                right: x + width / 2.0,
                bottom: y + height / 2.0,
            },
        }
    }

    fn query(
        images: Vec<NativeSnapImage>,
        ids: &[&str],
        dx: f32,
        dy: f32,
        threshold: f32,
    ) -> NativeSnapEvaluation {
        geometry_snap(
            images,
            ids.iter().map(|id| (*id).into()).collect(),
            dx,
            dy,
            threshold,
        )
        .unwrap()
    }

    #[test]
    fn edge_ties_precede_centers_and_matching_edges_form_a_corner() {
        let result = query(
            vec![
                image("a", 0.0, 0.0, 100.0, 100.0),
                image("b", 1.0, 1.0, 100.0, 100.0),
            ],
            &["a"],
            0.0,
            0.0,
            2.0,
        );
        assert_eq!((result.delta_x, result.delta_y), (1.0, 1.0));
        assert!(result.is_corner_snap);
        let x = result.axis_x.unwrap();
        assert!(!x.is_center && !x.moving_far && !x.target_far);
        assert_eq!((x.moving_edge_world, x.target_edge_world), (-50.0, -49.0));
        assert_eq!(result.group_bounds.unwrap().left, -49.0);
    }

    #[test]
    fn cross_edges_and_different_targets_do_not_form_a_corner() {
        let result = query(
            vec![
                image("a", 0.0, 0.0, 100.0, 100.0),
                image("b", 99.0, 1.0, 100.0, 100.0),
            ],
            &["a"],
            0.0,
            0.0,
            2.0,
        );
        assert!(!result.is_corner_snap);
        let x = result.axis_x.unwrap();
        assert!(x.moving_far && !x.target_far);
        let result = query(
            vec![
                image("a", 0.0, 0.0, 100.0, 100.0),
                image("x", 1.0, 30.0, 100.0, 1000.0),
                image("y", 30.0, 1.0, 1000.0, 100.0),
            ],
            &["a"],
            0.0,
            0.0,
            2.0,
        );
        assert_eq!(result.axis_x.unwrap().target_image_id, "x");
        assert_eq!(result.axis_y.unwrap().target_image_id, "y");
        assert!(!result.is_corner_snap);
    }

    #[test]
    fn strict_perpendicular_overlap_excludes_diagonal_touch() {
        let result = query(
            vec![
                image("a", 0.0, 0.0, 100.0, 100.0),
                image("b", 100.0, 100.0, 100.0, 100.0),
            ],
            &["a"],
            0.0,
            0.0,
            10.0,
        );
        assert!(result.axis_x.is_none() && result.axis_y.is_none() && result.proximity.is_none());
    }

    #[test]
    fn center_uses_aabb_probe_nearest_center_highlight_and_member_mean_adjustment() {
        let result = query(
            vec![
                image("a", -100.0, 0.0, 10.0, 100.0),
                image("b", 90.0, 0.0, 50.0, 100.0),
                image("target", 6.0, 0.0, 10.0, 100.0),
            ],
            &["a", "b"],
            0.0,
            0.0,
            2.0,
        );
        let x = result.axis_x.unwrap();
        assert!(x.is_center);
        assert_eq!(x.source_image_id, "b");
        assert_eq!(x.distance_world, 1.0);
        assert_eq!(x.moving_edge_world, -105.0);
        assert_eq!(result.delta_x, 11.0);
        assert_eq!(result.group_bounds.unwrap().left, -94.0);
    }

    #[test]
    fn proximity_ignores_center_candidates_and_survives_disabled_snap() {
        let images = vec![
            image("a", 0.0, 0.0, 100.0, 100.0),
            image("b", 5.0, 5.0, 20.0, 20.0),
        ];
        let result = query(images.clone(), &["a"], 0.0, 0.0, 10.0);
        assert!(result.axis_x.unwrap().is_center && result.axis_y.unwrap().is_center);
        assert_eq!(result.proximity.unwrap().distance_world, 35.0);
        let result = query(images, &["a"], 0.0, 0.0, 0.0);
        assert!(result.axis_x.is_none() && result.axis_y.is_none());
        assert_eq!(result.proximity.unwrap().distance_world, 35.0);
    }

    #[test]
    fn source_and_target_ties_keep_scene_order() {
        let result = query(
            vec![
                image("first", 0.0, 0.0, 100.0, 100.0),
                image("second", 0.0, 0.0, 100.0, 100.0),
                image("target1", 1.0, 1.0, 100.0, 100.0),
                image("target2", 1.0, 1.0, 100.0, 100.0),
            ],
            &["second", "first"],
            0.0,
            0.0,
            2.0,
        );
        let x = result.axis_x.unwrap();
        assert_eq!(x.source_image_id, "first");
        assert_eq!(x.target_image_id, "target1");
        assert_eq!(result.proximity.unwrap().target_image_id, "target1");
    }

    #[test]
    fn float_rounding_is_applied_before_distance_and_tie_comparisons() {
        let result = query(
            vec![
                image("first", 16_777_214.0, 0.0, 0.0, 10.0),
                image("rounded", 16_777_216.0, 0.0, 0.0, 10.0),
                image("target", 16_777_216.0, 0.0, 0.0, 10.0),
            ],
            &["first", "rounded"],
            1.0,
            0.0,
            0.5,
        );
        assert_eq!(result.axis_x.unwrap().source_image_id, "rounded");
        assert_eq!(result.delta_x, 0.0);
    }

    #[test]
    fn malformed_and_oversized_requests_are_errors() {
        let images = vec![
            image("a", 0.0, 0.0, 100.0, 100.0),
            image("b", 1.0, 1.0, 100.0, 100.0),
        ];
        assert!(geometry_snap(images.clone(), vec!["a".into()], f32::NAN, 0.0, 2.0).is_err());
        let mut invalid = images.clone();
        invalid[1].bounds.left = f32::INFINITY;
        assert!(geometry_snap(invalid, vec!["a".into()], 0.0, 0.0, 2.0).is_err());
        assert!(
            geometry_snap(vec![images[0].clone(); 2], vec!["a".into()], 0.0, 0.0, 2.0).is_err()
        );
        assert!(geometry_snap(
            vec![images[0].clone(); 4097],
            vec!["a".into()],
            0.0,
            0.0,
            2.0
        )
        .is_err());
    }
}
