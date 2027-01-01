package ir.hojjat.aethervpn;

/** v2.30 pill direction/hysteresis checks. */
final class NotifPillTests {
    private NotifPillTests() {}

    static void run() {
        NotifPill p = new NotifPill();
        Check.that("pill idle defaults to download", p.update(0, 0));
        Check.that("pill near-zero stays download", p.update(100, 400));
        Check.that("pill download dominant", p.update(500_000, 10_000));
        // Upload takes over only after two clear samples.
        Check.that("pill first upload sample does not flip yet", p.update(10_000, 500_000));
        Check.that("pill second upload sample flips to upload", !p.update(10_000, 500_000));
        Check.that("pill similar rates do not flicker back", !p.update(200_000, 220_000));
        Check.that("pill first download sample does not flip yet", !p.update(500_000, 10_000));
        Check.that("pill second download sample flips back", p.update(500_000, 10_000));
        // A single spike must not flip the arrow.
        Check.that("pill upload spike held", p.update(0, 900_000));
        Check.that("pill spike forgotten", p.update(300_000, 0));
        // Idle resets to download even from upload.
        p.update(0, 500_000);
        Check.that("pill upload again", !p.update(0, 500_000));
        Check.that("pill idle resets to download", p.update(0, 0));
        // Margin: slightly higher upload is not dominance.
        Check.that("pill 1.4x upload is not dominant", p.update(100_000, 140_000));
        Check.that("pill 1.4x upload still not dominant", p.update(100_000, 140_000));
    }
}
