use pockref_core::geometry::*;
use serde_json::{json, Value};

fn image(id: &str, width: f64, height: f64, rotation: f64) -> Value {
    json!({"id":id,"center":{"x":0.0,"y":0.0},"displaySize":{"width":width,"height":height},
        "scale":1.0,"rotationDegrees":rotation,"intrinsicWidth":4096,"intrinsicHeight":2048,
        "flipX":false,"flipY":false,"zIndex":0})
}

fn near(a: f64, b: f64) {
    assert!((a - b).abs() < 1e-7, "{a} differs from {b}");
}

#[test]
fn rotated_footprint_wraps_corners_in_all_quadrants() {
    for rotation in [45.0, 135.0, 225.0, 315.0, -45.0, 405.0] {
        let fp = image_rotated_footprint(&image("a", 100.0, 50.0, rotation)).unwrap();
        near(fp.width, 150.0 / 2.0_f64.sqrt());
        near(fp.height, fp.width);
    }
}

#[test]
fn image_aabb_uses_scale_and_ignores_crop_extents_like_kotlin() {
    let mut image = image("a", 100.0, 50.0, 90.0);
    image["scale"] = json!(2.0);
    image["center"] = json!({"x":5,"y":10});
    image["cropRect"] = json!({"left":0.2,"top":0.2,"right":0.8,"bottom":0.8});
    let bounds = image_aabb(&image).unwrap();
    near(bounds.left, -45.0);
    near(bounds.right, 55.0);
    near(bounds.top, -90.0);
    near(bounds.bottom, 110.0);
    assert_eq!(scene_bounds(&json!({"images":[]})).unwrap(), None);
}

#[test]
fn hit_test_uses_oriented_rectangle_z_order_and_locked_selectability() {
    let mut front = image("front", 100.0, 20.0, 45.0);
    front["zIndex"] = json!(3);
    front["locked"] = json!(true);
    let back = image("back", 100.0, 100.0, 0.0);
    let scene = json!({"images":[back,front]});
    assert_eq!(
        hit_test(&scene, Point { x: 0.0, y: 0.0 }, 0.0).unwrap(),
        vec!["front", "back"]
    );
    assert_eq!(
        hit_test(&scene, Point { x: 35.0, y: -35.0 }, 0.0).unwrap(),
        vec!["back"]
    );
    assert!(hit_test(&scene, Point { x: 0.0, y: 0.0 }, 60.0)
        .unwrap()
        .is_empty());
}

#[test]
fn hit_test_respects_editing_group_and_equal_z_stability() {
    let scene = json!({"images":[image("a",50.0,50.0,0.0),image("b",50.0,50.0,0.0)],"groups":[{"id":"g","imageIds":["b"]}],"editingGroupId":"g"});
    assert_eq!(hit_test(&scene, Point::default(), 0.0).unwrap(), vec!["b"]);
    let scene = json!({"images":[image("a",50.0,50.0,0.0),image("b",50.0,50.0,0.0)]});
    assert_eq!(
        hit_test(&scene, Point::default(), 0.0).unwrap(),
        vec!["a", "b"]
    );
}

#[test]
fn full_image_tiles_are_center_prioritized_and_camel_case() {
    let image = image("a", 400.0, 200.0, 0.0);
    let tiles = visible_tiles(
        &image,
        Rect {
            left: -200.0,
            top: -100.0,
            right: 200.0,
            bottom: 100.0,
        },
    )
    .unwrap();
    assert_eq!(tiles.len(), 8);
    assert!(tiles[0].column == 1 || tiles[0].column == 2);
    assert!(tiles
        .iter()
        .all(|tile| tile.source_width == 1024 && tile.source_height == 1024));
    let value = serde_json::to_value(&tiles[0]).unwrap();
    assert_eq!(value["imageId"], "a");
    assert!(value.get("source_left").is_none());
}

#[test]
fn asymmetric_crop_mirror_maps_correct_source_tiles() {
    let mut image = image("a", 400.0, 200.0, 0.0);
    image["cropRect"] = json!({"left":0.25,"top":0.0,"right":0.75,"bottom":1.0});
    let left = Rect {
        left: -200.0,
        top: -100.0,
        right: 0.0,
        bottom: 0.0,
    };
    let normal = visible_tiles(&image, left).unwrap();
    assert_eq!(normal.len(), 1);
    assert_eq!((normal[0].column, normal[0].row), (1, 0));
    image["flipX"] = json!(true);
    image["flipY"] = json!(true);
    let mirrored = visible_tiles(&image, left).unwrap();
    assert_eq!(mirrored.len(), 1);
    assert_eq!((mirrored[0].column, mirrored[0].row), (2, 1));
}

#[test]
fn rotated_tile_inverse_mapping_and_edge_pixels() {
    let mut image = image("a", 400.0, 200.0, 90.0);
    let tiles = visible_tiles(
        &image,
        Rect {
            left: 0.0,
            top: -200.0,
            right: 100.0,
            bottom: 0.0,
        },
    )
    .unwrap();
    assert_eq!(tiles.len(), 2);
    assert!(tiles.iter().all(|t| t.row == 0 && t.column <= 1));
    image["rotationDegrees"] = json!(0.0);
    image["intrinsicWidth"] = json!(2050);
    image["intrinsicHeight"] = json!(1025);
    let tiles = visible_tiles(
        &image,
        Rect {
            left: -200.0,
            top: -100.0,
            right: 200.0,
            bottom: 100.0,
        },
    )
    .unwrap();
    assert_eq!(tiles.len(), 6);
    let edge = tiles.iter().find(|t| t.column == 2 && t.row == 1).unwrap();
    assert_eq!((edge.source_width, edge.source_height), (2, 1));
}

#[test]
fn off_image_viewports_and_rotated_aabb_corners_do_not_request_tiles() {
    let mut image = image("a", 100.0, 100.0, 0.0);
    image["cropRect"] = json!({"left":0.25,"top":0.25,"right":0.75,"bottom":0.75});
    assert!(visible_tiles(
        &image,
        Rect {
            left: 60.0,
            top: 0.0,
            right: 70.0,
            bottom: 10.0
        }
    )
    .unwrap()
    .is_empty());
    image["rotationDegrees"] = json!(45.0);
    assert!(visible_tiles(
        &image,
        Rect {
            left: 60.0,
            top: 60.0,
            right: 70.0,
            bottom: 70.0
        }
    )
    .unwrap()
    .is_empty());
}

#[test]
fn tile_plans_reject_unbounded_allocations_and_bad_rectangles() {
    let image = image("a", 400.0, 200.0, 0.0);
    let viewport = Rect {
        left: -200.0,
        top: -100.0,
        right: 200.0,
        bottom: 100.0,
    };
    assert!(visible_tiles_with_options(&image, viewport, 1, 100).is_err());
    assert!(visible_tiles_with_options(&image, viewport, 0, 100).is_err());
    assert!(visible_tiles(
        &image,
        Rect {
            left: f64::NAN,
            ..viewport
        }
    )
    .is_err());
}

#[test]
fn top_alignment_packs_rotated_footprints_without_overlap() {
    let a = image("a", 100.0, 50.0, 45.0);
    let mut b = image("b", 80.0, 120.0, 0.0);
    b["center"] = json!({"x":200.0,"y":40.0});
    let aligned = align_images(&[a, b], AlignMode::Top, 15.0).unwrap();
    let a = image_aabb(&aligned[0]).unwrap();
    let b = image_aabb(&aligned[1]).unwrap();
    near(a.top, b.top);
    near(b.left - a.right, 15.0);
}

#[test]
fn size_alignment_targets_aabb_dimension_and_keeps_existing_scale() {
    let mut a = image("a", 100.0, 50.0, 45.0);
    a["scale"] = json!(2.0);
    let b = image("b", 80.0, 120.0, 0.0);
    let aligned = align_images(&[a, b], AlignMode::Width, 15.0).unwrap();
    near(image_rotated_footprint(&aligned[0]).unwrap().width, 80.0);
    near(image_rotated_footprint(&aligned[1]).unwrap().width, 80.0);
}

#[test]
fn row_pack_preserves_scale_order_and_centers_rows() {
    let images = vec![
        image("a", 100.0, 50.0, 0.0),
        image("b", 80.0, 100.0, 0.0),
        image("c", 120.0, 70.0, 0.0),
    ];
    let packed = row_pack(&images, 200.0, 10.0).unwrap();
    assert_eq!(
        packed
            .iter()
            .map(|v| v["id"].as_str().unwrap())
            .collect::<Vec<_>>(),
        vec!["a", "b", "c"]
    );
    let a = image_aabb(&packed[0]).unwrap();
    let b = image_aabb(&packed[1]).unwrap();
    let c = image_aabb(&packed[2]).unwrap();
    near(b.left - a.right, 10.0);
    near(a.union(b).center().x, 0.0);
    near(c.center().x, 0.0);
    near(c.top - a.union(b).bottom, 10.0);
    near(images_bounds(&packed).unwrap().unwrap().center().y, 0.0);
}

#[test]
fn max_alignment_preserves_android_preclamp_placement() {
    let small = image("small", 1.0, 1.0, 0.0);
    let big = image("big", 100.0, 100.0, 0.0);
    let result = align_images(&[small, big], AlignMode::Max, 15.0).unwrap();
    near(result[0]["scale"].as_f64().unwrap(), 5.0);
    near(result[0]["center"]["x"].as_f64().unwrap(), 0.0);
    near(result[0]["center"]["y"].as_f64().unwrap(), 0.0);
    near(result[1]["center"]["y"].as_f64().unwrap(), 115.0);
}

#[test]
fn layout_retains_unknown_nested_point_fields_and_sources() {
    let mut first = image("a", 100.0, 50.0, 0.0);
    first["center"]["unit"] = json!("legacy");
    first["source"] = json!({"path":"/a","offset":u64::MAX-100,"length":50});
    let images = vec![first.clone(), image("b", 80.0, 100.0, 0.0)];
    for output in [
        align_images(&images, AlignMode::Top, 15.0).unwrap(),
        row_pack(&images, 200.0, 2.0).unwrap(),
        auto_layout(
            &images,
            Size {
                width: 804.0,
                height: 604.0,
            },
            2.0,
            2.0,
            None,
        )
        .unwrap(),
    ] {
        let result = output.iter().find(|image| image["id"] == "a").unwrap();
        assert_eq!(result["center"]["unit"], "legacy");
        assert_eq!(result["source"], first["source"]);
    }
}

#[test]
fn viewport_layout_matches_equal_height_kotlin_fixture() {
    let mut first = image("a", 100.0, 100.0, 0.0);
    first["scale"] = json!(4.0);
    let mut second = image("b", 100.0, 100.0, 0.0);
    second["scale"] = json!(0.5);
    let images = vec![first, second];
    let result = auto_layout(
        &images,
        Size {
            width: 404.0,
            height: 204.0,
        },
        2.0,
        2.0,
        None,
    )
    .unwrap();
    for (index, expected_x) in [-81.0, 81.0].into_iter().enumerate() {
        near(result[index]["center"]["x"].as_f64().unwrap(), expected_x);
        near(result[index]["center"]["y"].as_f64().unwrap(), 0.0);
        near(result[index]["scale"].as_f64().unwrap(), 1.6);
    }
    let result = auto_layout(
        &images,
        Size {
            width: 404.0,
            height: 204.0,
        },
        2.0,
        2.0,
        Some(50.0),
    )
    .unwrap();
    near(result[0]["center"]["y"].as_f64().unwrap(), 212.0);
}

#[test]
fn viewport_layout_single_image_fits_base_rotated_footprint() {
    let mut image = image("a", 100.0, 50.0, 90.0);
    image["scale"] = json!(3.0);
    let result = auto_layout(
        &[image],
        Size {
            width: 204.0,
            height: 304.0,
        },
        2.0,
        2.0,
        Some(60.0),
    )
    .unwrap();
    near(result[0]["scale"].as_f64().unwrap(), 3.0);
    near(result[0]["center"]["y"].as_f64().unwrap(), 212.0);
    let bounds = image_aabb(&result[0]).unwrap();
    near(bounds.width(), 150.0);
    near(bounds.height(), 300.0);
}

#[test]
fn viewport_layout_rows_keep_original_z_ties_and_fit_available_height() {
    let images = vec![
        image("a", 200.0, 80.0, 35.0),
        image("b", 50.0, 400.0, -70.0),
        image("c", 700.0, 30.0, 0.0),
        image("d", 200.0, 200.0, 120.0),
    ];
    let result = auto_layout(
        &images,
        Size {
            width: 604.0,
            height: 404.0,
        },
        2.0,
        2.0,
        None,
    )
    .unwrap();
    assert_eq!(
        result
            .iter()
            .map(|image| image["id"].as_str().unwrap())
            .collect::<Vec<_>>(),
        ["a", "b", "c", "d"]
    );
    let bounds = images_bounds(&result).unwrap().unwrap();
    assert!(bounds.top >= -200.0 - 1e-7 && bounds.bottom <= 200.0 + 1e-7);
    near(bounds.center().y, 0.0);
}

#[test]
fn group_layout_grid_matches_android_cells_and_bounds_padding() {
    let bounds = Rect {
        left: -62.0,
        top: -37.0,
        right: 62.0,
        bottom: 37.0,
    };
    let result = layout_grid(
        &[bounds; 3],
        Size {
            width: 406.0,
            height: 206.0,
        },
        2.0,
        2.0,
    )
    .unwrap();
    near(result[0].center.x, -101.0);
    near(result[0].center.y, -51.0);
    near(result[1].center.x, 101.0);
    near(result[2].center.y, 51.0);
    near(result[0].scale_factor, 100.0 / 74.0);
}

#[test]
fn layout_rejects_nonfinite_or_inverted_geometry() {
    let images = [image("a", 100.0, 100.0, 0.0)];
    for size in [
        Size {
            width: f64::NAN,
            height: 200.0,
        },
        Size {
            width: 4.0,
            height: 200.0,
        },
        Size {
            width: 200.0,
            height: 0.0,
        },
    ] {
        assert!(auto_layout(&images, size, 2.0, 2.0, None).is_err());
    }
    assert!(auto_layout(
        &images,
        Size {
            width: 200.0,
            height: 200.0
        },
        2.0,
        2.0,
        Some(f64::INFINITY)
    )
    .is_err());
    assert!(layout_grid(
        &[Rect {
            left: 10.0,
            top: 0.0,
            right: 0.0,
            bottom: 20.0
        }],
        Size {
            width: 200.0,
            height: 200.0
        },
        2.0,
        2.0
    )
    .is_err());
}

#[test]
fn snap_uses_rotated_edges_and_requires_perpendicular_overlap() {
    let a = image("a", 100.0, 50.0, 45.0);
    let mut b = image("b", 80.0, 80.0, 0.0);
    b["center"] = json!({"x":150,"y":0});
    let scene = json!({"images":[a,b]});
    let result = snap(&scene, &["a".into()], Point { x: 55.0, y: 0.0 }, 4.0).unwrap();
    let axis = result.x.unwrap();
    assert_eq!(axis.kind, SnapKind::Edge);
    near(result.dx, 110.0 - 150.0 / 2.0_f64.sqrt() / 2.0);
    let result = snap(&scene, &["a".into()], Point { x: 55.0, y: 500.0 }, 4.0).unwrap();
    assert!(result.x.is_none());
}

#[test]
fn snap_sub_image_edge_wins_and_center_applies_kotlin_mean() {
    let a = image("a", 20.0, 20.0, 0.0);
    let mut b = image("b", 100.0, 20.0, 0.0);
    b["center"] = json!({"x":100,"y":0});
    let mut target = image("t", 40.0, 100.0, 0.0);
    target["center"] = json!({"x":170,"y":0});
    let result = snap(
        &json!({"images":[a,b,target]}),
        &["a".into(), "b".into()],
        Point { x: 1.0, y: 0.0 },
        2.0,
    )
    .unwrap();
    near(result.dx, 0.0);
    assert_eq!(result.x.unwrap().source_image_id, "b");
    let a = image("a", 20.0, 20.0, 0.0);
    let mut target = image("t", 100.0, 100.0, 0.0);
    target["center"] = json!({"x":3,"y":0});
    let result = snap(
        &json!({"images":[a,target]}),
        &["a".into()],
        Point { x: 1.0, y: 0.0 },
        3.0,
    )
    .unwrap();
    assert_eq!(result.x.unwrap().kind, SnapKind::Center);
    near(result.dx, 3.0);
}

#[test]
fn text_drawing_corners_use_box_without_touch_padding_and_radians() {
    let text = json!({"text":"note","position":{"x":0,"y":0},"boxSize":{"width":20.9,"height":10},"rotation":std::f64::consts::FRAC_PI_2});
    let corners = markup_text_corners(&text, None).unwrap();
    near(corners[0].x, 5.0);
    near(corners[0].y, -10.0);
    let text = json!({"text":"note","position":{"x":0,"y":0}});
    assert!(markup_text_corners(&text, None).unwrap().is_empty());
    assert_eq!(
        markup_text_corners(
            &text,
            Some(Size {
                width: 20.0,
                height: 10.0
            })
        )
        .unwrap()
        .len(),
        4
    );
}

#[test]
fn markup_shape_geometry_accounts_for_arrow_heads_and_rotation() {
    let arrow = json!({"kind":"arrow","points":[{"x":0,"y":0},{"x":10,"y":0}],"lineWidth":4});
    let points = markup_stroke_points(&arrow).unwrap();
    assert_eq!(points.len(), 4);
    assert!(points.iter().any(|p| p.y > 0.0));
    let rectangle = json!({"kind":"rectangle","points":[{"x":-10,"y":-5},{"x":10,"y":5}],"rotation":std::f64::consts::FRAC_PI_2});
    let points = markup_stroke_points(&rectangle).unwrap();
    assert!(points.iter().all(|p| p.x.abs() <= 5.0 + 1e-9));
    assert!(points.iter().any(|p| p.y > 9.0));
}
