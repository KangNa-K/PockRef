use super::{failure, guarded, parse_json, NativeRect, NativeResult};
use pockref_core::geometry::{self, AlignMode, Point, Rect, Size};
use serde_json::Value;
use std::collections::HashSet;

const MAX_LAYOUT_IMAGES: usize = 4096;
const MAX_LAYOUT_JSON_BYTES: usize = 4 * 1024 * 1024;

#[derive(Clone, Debug, uniffi::Record)]
pub struct NativeImagePose {
    pub image_id: String,
    pub center_x: f32,
    pub center_y: f32,
    pub scale: f32,
}

#[derive(Clone, Copy, Debug, uniffi::Record)]
pub struct NativeLayoutPlacement {
    pub center_x: f32,
    pub center_y: f32,
    pub scale_factor: f32,
}

fn images(json: &str) -> NativeResult<Vec<Value>> {
    if json.len() > MAX_LAYOUT_JSON_BYTES {
        return Err(failure(413, "Geometry JSON exceeds 4 MiB"));
    }
    let value = parse_json(json)?;
    let images = value
        .as_array()
        .ok_or_else(|| failure(400, "Expected geometry image array"))?;
    if images.len() > MAX_LAYOUT_IMAGES {
        return Err(failure(413, "Geometry image count exceeds 4096"));
    }
    let mut ids = HashSet::new();
    for image in images {
        let id = image["id"]
            .as_str()
            .ok_or_else(|| failure(400, "Missing geometry image ID"))?;
        if id.is_empty() || id.len() > 1024 || !ids.insert(id) {
            return Err(failure(400, "Invalid or duplicate geometry image ID"));
        }
        geometry::image_aabb(image).map_err(|error| failure(422, error))?;
    }
    Ok(images.clone())
}

fn finite_float(value: f64) -> NativeResult<f32> {
    let result = value as f32;
    if !result.is_finite() {
        return Err(failure(422, "Geometry result exceeds Android Float range"));
    }
    Ok(result)
}

fn poses(images: Vec<Value>) -> NativeResult<Vec<NativeImagePose>> {
    images
        .into_iter()
        .map(|image| {
            let center =
                Point::from_value(&image["center"]).map_err(|error| failure(422, error))?;
            let scale = finite_float(image["scale"].as_f64().unwrap_or(1.0))?;
            if scale <= 0.0 {
                return Err(failure(422, "Invalid geometry result scale"));
            }
            Ok(NativeImagePose {
                image_id: image["id"].as_str().unwrap().to_owned(),
                center_x: finite_float(center.x)?,
                center_y: finite_float(center.y)?,
                scale,
            })
        })
        .collect()
}

#[uniffi::export]
pub fn geometry_align(
    images_json: String,
    mode: u32,
    gap: f32,
) -> NativeResult<Vec<NativeImagePose>> {
    guarded(|| {
        let mode = match mode {
            0 => AlignMode::Top,
            1 => AlignMode::Bottom,
            2 => AlignMode::Left,
            3 => AlignMode::Right,
            4 => AlignMode::Width,
            5 => AlignMode::Height,
            6 => AlignMode::Max,
            7 => AlignMode::Min,
            _ => return Err(failure(400, "Unknown Android alignment ordinal")),
        };
        poses(
            geometry::align_images(&images(&images_json)?, mode, f64::from(gap))
                .map_err(|error| failure(422, error))?,
        )
    })
}

#[uniffi::export]
pub fn geometry_row_pack(
    images_json: String,
    max_row_width: f32,
    gap: f32,
) -> NativeResult<Vec<NativeImagePose>> {
    guarded(|| {
        poses(
            geometry::row_pack(
                &images(&images_json)?,
                f64::from(max_row_width),
                f64::from(gap),
            )
            .map_err(|error| failure(422, error))?,
        )
    })
}

#[uniffi::export]
pub fn geometry_auto_layout(
    images_json: String,
    viewport_width: f32,
    viewport_height: f32,
    gap: f32,
    edge_padding: f32,
    existing_bottom: Option<f32>,
) -> NativeResult<Vec<NativeImagePose>> {
    guarded(|| {
        poses(
            geometry::auto_layout(
                &images(&images_json)?,
                Size {
                    width: f64::from(viewport_width),
                    height: f64::from(viewport_height),
                },
                f64::from(gap),
                f64::from(edge_padding),
                existing_bottom.map(f64::from),
            )
            .map_err(|error| failure(422, error))?,
        )
    })
}

#[uniffi::export]
pub fn geometry_layout_units(
    bounds: Vec<NativeRect>,
    viewport_width: f32,
    viewport_height: f32,
    gap: f32,
    edge_padding: f32,
) -> NativeResult<Vec<NativeLayoutPlacement>> {
    guarded(|| {
        if bounds.len() > MAX_LAYOUT_IMAGES {
            return Err(failure(413, "Geometry unit count exceeds 4096"));
        }
        let bounds: Vec<_> = bounds
            .into_iter()
            .map(|b| Rect {
                left: f64::from(b.left),
                top: f64::from(b.top),
                right: f64::from(b.right),
                bottom: f64::from(b.bottom),
            })
            .collect();
        geometry::layout_grid(
            &bounds,
            Size {
                width: f64::from(viewport_width),
                height: f64::from(viewport_height),
            },
            f64::from(gap),
            f64::from(edge_padding),
        )
        .map_err(|error| failure(422, error))?
        .into_iter()
        .map(|placement| {
            Ok(NativeLayoutPlacement {
                center_x: finite_float(placement.center.x)?,
                center_y: finite_float(placement.center.y)?,
                scale_factor: finite_float(placement.scale_factor)?,
            })
        })
        .collect()
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn fixture() -> String {
        json!([
            {"id":"a","center":{"x":0,"y":0},"displaySize":{"width":100,"height":50},"scale":2,"rotationDegrees":0,"zIndex":1},
            {"id":"b","center":{"x":300,"y":0},"displaySize":{"width":80,"height":100},"scale":1,"rotationDegrees":0,"zIndex":0}
        ]).to_string()
    }

    #[test]
    fn source_free_images_support_every_alignment_ordinal() {
        for mode in 0..8 {
            assert_eq!(geometry_align(fixture(), mode, 15.0).unwrap().len(), 2);
        }
        assert!(geometry_align(fixture(), 8, 15.0).is_err());
    }

    #[test]
    fn row_pack_preserves_scale_and_input_order() {
        let poses = geometry_row_pack(fixture(), 200.0, 2.0).unwrap();
        assert_eq!(
            poses
                .iter()
                .map(|p| p.image_id.as_str())
                .collect::<Vec<_>>(),
            ["a", "b"]
        );
        assert_eq!((poses[0].scale, poses[1].scale), (2.0, 1.0));
        assert_eq!((poses[0].center_x, poses[0].center_y), (0.0, -51.0));
        assert_eq!((poses[1].center_x, poses[1].center_y), (0.0, 51.0));
    }

    #[test]
    fn malformed_duplicate_and_oversized_requests_are_errors() {
        assert!(geometry_align("{}".into(), 0, 15.0).is_err());
        assert!(geometry_row_pack(fixture(), f32::NAN, 2.0).is_err());
        assert!(geometry_auto_layout(fixture(), 0.0, 100.0, 2.0, 2.0, None).is_err());
        let mut values: Value = serde_json::from_str(&fixture()).unwrap();
        values[1]["id"] = json!("a");
        assert!(geometry_align(values.to_string(), 0, 15.0).is_err());
        assert!(geometry_align(" ".repeat(MAX_LAYOUT_JSON_BYTES + 1), 0, 15.0).is_err());
        let units = vec![
            NativeRect {
                left: 0.0,
                top: 0.0,
                right: 1.0,
                bottom: 1.0
            };
            MAX_LAYOUT_IMAGES + 1
        ];
        assert!(geometry_layout_units(units, 100.0, 100.0, 2.0, 2.0).is_err());
    }

    #[test]
    fn auto_layout_backsolves_absolute_scale_and_orders_by_layer() {
        let poses = geometry_auto_layout(fixture(), 304.0, 204.0, 2.0, 2.0, None).unwrap();
        assert_eq!(
            poses
                .iter()
                .map(|p| p.image_id.as_str())
                .collect::<Vec<_>>(),
            ["b", "a"]
        );
        assert!(poses
            .iter()
            .all(|p| p.scale > 0.0 && p.center_x.is_finite() && p.center_y.is_finite()));
    }

    #[test]
    fn unit_grid_uses_original_bounds_and_two_unit_spacing() {
        let bounds = NativeRect {
            left: -50.0,
            top: -25.0,
            right: 50.0,
            bottom: 25.0,
        };
        let places = geometry_layout_units(vec![bounds, bounds], 406.0, 204.0, 2.0, 2.0).unwrap();
        assert_eq!((places[0].center_x, places[1].center_x), (-101.0, 101.0));
        assert_eq!(places[0].scale_factor, 2.0);
    }
}
