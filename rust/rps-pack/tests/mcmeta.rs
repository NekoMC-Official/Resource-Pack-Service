use serde_json::json;

#[test]
fn prefers_min_and_max_format() {
    let meta = json!({"pack":{"min_format":97,"max_format":98}});
    assert_eq!(
        rps_pack::mcmeta::interval(&meta, "probe").unwrap(),
        (97, 98)
    );
}

#[test]
fn falls_back_to_supported_formats() {
    let meta = json!({"pack":{"supported_formats":[97,99]}});
    assert_eq!(
        rps_pack::mcmeta::interval(&meta, "probe").unwrap(),
        (97, 99)
    );
}

#[test]
fn target_checks_major_ranges_without_falling_back_on_malformed_metadata() {
    use rps_pack::mcmeta::check_target;
    for pack in [
        json!({"min_format":[75,0],"max_format":[97,2]}),
        json!({"supported_formats":{"min_inclusive":75,"max_inclusive":97}}),
        json!({"pack_format":97}),
    ] {
        check_target(&json!({"pack":pack}), "layer", 97).unwrap();
    }
    for pack in [
        json!({"min_format":97,"pack_format":97}),
        json!({"max_format":75,"min_format":97}),
        json!({"supported_formats":[97,"bad"]}),
    ] {
        assert!(check_target(&json!({"pack":pack}), "layer", 97).is_err());
    }
}
