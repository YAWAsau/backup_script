//! Display-only binary units; never use the formatted text for byte accounting.
pub fn binary(mut value: f64) -> String {
    const UNITS: [&str; 7] = ["B", "KB", "MB", "GB", "TB", "PB", "EB"];
    let mut unit = 0;
    while unit + 1 < UNITS.len() && (value * 100.0).round() >= 102_400.0 {
        value /= 1024.0;
        unit += 1;
    }
    // Explicit half-up rounding for nonnegative sizes/rates, including exact ties.
    format!("{:.2} {}", (value * 100.0).round() / 100.0, UNITS[unit])
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn shared_display_contract() {
        for line in include_str!("../../ci/fixtures/size_display.tsv").lines() {
            let (bytes, expected) = line.split_once('\t').unwrap();
            assert_eq!(binary(bytes.parse::<u64>().unwrap() as f64), expected, "{bytes}");
        }
    }
    #[test]
    fn half_up_and_unit_boundaries() {
        for (bytes, expected) in [
            (0, "0.00 B"), (1, "1.00 B"), (1023, "1023.00 B"),
            (1024, "1.00 KB"), (1152, "1.13 KB"), (1148, "1.12 KB"),
            (1048570, "1023.99 KB"), (1048571, "1.00 MB"),
            (1179648, "1.13 MB"), (19350547058, "18.02 GB"),
            (1u64 << 60, "1.00 EB"), (u64::MAX, "16.00 EB"),
        ] { assert_eq!(binary(bytes as f64), expected, "{bytes}"); }
        assert_eq!(binary(1.125), "1.13 B");
    }
}
