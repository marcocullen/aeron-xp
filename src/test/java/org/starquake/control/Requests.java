package org.starquake.control;

/** Requests for tests, as the control panel writes them. */
final class Requests {
    static final String CONFIG = """
            {"enabled":true,"markupTicks":[0,1,2,4],"minSpreadTicks":2,"maxSpreadTicks":500,"skewTicks":0,\
            "intervalMicros":5000,"breakoutMilliBps":50,"breakoutFloorMicros":1000,"maxVolume":25000000}""";

    private Requests() {
    }

    static String changes(String... cells) {
        return "{\"changes\":[" + String.join(",", cells) + "]}";
    }

    static String cell(String pair, int tier, long basedOnRevision, String config) {
        return "{\"pair\":\"" + pair + "\",\"tier\":" + tier + ",\"basedOnRevision\":" + basedOnRevision
                + ",\"config\":" + config + "}";
    }

    static String skewed(String pair, int tier, long basedOnRevision, int skewTicks) {
        return cell(pair, tier, basedOnRevision, CONFIG.replace("\"skewTicks\":0", "\"skewTicks\":" + skewTicks));
    }
}
