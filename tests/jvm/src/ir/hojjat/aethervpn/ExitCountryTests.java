package ir.hojjat.aethervpn;

/** v2.15: plain-IP verify winner carries no country; trace does. */
final class ExitCountryTests {
    private ExitCountryTests() {}

    static void run() {
        Check.eq("exit country: trace", "CA",
                SocksTrace.exitCountry("149.88.98.166  •  CA  •  warp=off"));
        Check.eq("exit country: plain ip has none", null,
                SocksTrace.exitCountry("149.88.98.166"));
        Check.eq("exit country: empty", null, SocksTrace.exitCountry(""));
        Check.eq("exit country: null", null, SocksTrace.exitCountry(null));
        Check.eq("exit country: warp field is not a country", null,
                SocksTrace.exitCountry("1.2.3.4  •  warp=on"));
        Check.that("exit country: hasCountry trace",
                SocksTrace.exitHasCountry("1.2.3.4  •  DE"));
        Check.that("exit country: hasCountry plain ip false",
                !SocksTrace.exitHasCountry("1.2.3.4"));
    }
}
