package org.starquake.rfqload;

import org.starquake.rfq.AeronRfqClient;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/** What the simulator was told to do, as {@code key=value}. */
record LoadOptions(List<AeronRfqClient.Instance> instances, int echoes, List<Phase> phases, int clients, int connections,
                   int heavyClient, long timeoutNanos, int maxInFlight, long seed, String out, String quotesFrom,
                   String clientsFrom, int checkOneIn) {
    static final String USAGE = """
            usage: RfqLoadMain [key=value ...]
              scenario=steady    calm, steady, burst (calm, then two requests from every client within a second),
                                 one-pair, one-client (nine in ten requests), or step
              rate=10000         requests a second. For calm, and the calm before the burst, 100
              rates=2000,5000,10000,20000,50000     for step: each in turn
              seconds=30         of each phase. The burst itself takes one. For step 10
              warmup=5           seconds at up to 5,000 a second before it all, with a result of its own
              clients=5000 connections=32 heavyClient=1
              requests=<channel>,<channel>    of the RFQ instances. Default: aeron:udp?endpoint=localhost:40031 and 40032
              answers=<channel>,<channel>     in the same order. Default: aeron:udp?control-mode=response|control=localhost:40041
                                              and 40042
              echo=<n>           talk to n built-in services that answer at once, to see how fast the simulator itself is
              timeoutMillis=250 maxInFlight=8192 (for each connection) seed=1
              out=<file>         one JSON object for each phase, each on a line of its own
              clientsFrom=<channel>    the control service's, stream 4002: times by tier for all clients, not only the first four
              quotesFrom=<channel>     the engine's client channel: with clientsFrom, check prices. Costs processor time
              checkOneIn=20      check one in so many answers
            Exit code 1: it could not start. 2: a request was not accounted for, or an answer was wrong""";

    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    /** @throws IllegalArgumentException if something is unknown or makes no sense */
    static LoadOptions parse(String... args) {
        Map<String, String> given = new HashMap<>();
        for (String arg : args) {
            int equals = arg.indexOf('=');
            if (equals < 1 || given.put(arg.substring(0, equals), arg.substring(equals + 1)) != null) {
                throw new IllegalArgumentException("not key=value, or given twice: " + arg);
            }
        }
        int echoes = number(given, "echo", 0);
        List<String> requests = list(given, "requests",
                "aeron:udp?endpoint=localhost:40031,aeron:udp?endpoint=localhost:40032");
        List<String> answers = list(given, "answers", "aeron:udp?control-mode=response|control=localhost:40041,"
                + "aeron:udp?control-mode=response|control=localhost:40042");
        if (requests.size() != answers.size()) {
            throw new IllegalArgumentException("as many requests as answers: " + requests + " " + answers);
        }
        List<AeronRfqClient.Instance> instances = IntStream.range(0, requests.size())
                .mapToObj(i -> new AeronRfqClient.Instance(requests.get(i), answers.get(i))).toList();
        int clients = number(given, "clients", 5_000);
        LoadOptions options = new LoadOptions(instances, echoes, phases(given, clients), clients,
                number(given, "connections", 32), number(given, "heavyClient", 1),
                TimeUnit.MILLISECONDS.toNanos(number(given, "timeoutMillis", 250)), number(given, "maxInFlight", 8_192),
                number(given, "seed", 1), given.remove("out"), given.remove("quotesFrom"), given.remove("clientsFrom"),
                number(given, "checkOneIn", 20));
        if (!given.isEmpty()) {
            throw new IllegalArgumentException("unknown: " + given.keySet());
        }
        if (options.quotesFrom != null && options.clientsFrom == null) {
            throw new IllegalArgumentException("prices can be checked only with clientsFrom too");
        }
        if (options.connections < 1 || options.checkOneIn < 1 || echoes < 0 || options.timeoutNanos < 1
                || options.maxInFlight < 1 || options.maxInFlight > AeronRfqClient.MAX_IN_FLIGHT) {
            throw new IllegalArgumentException("connections, checkOneIn and timeoutMillis must be at least 1, echo at least "
                    + "0, and maxInFlight 1 to " + AeronRfqClient.MAX_IN_FLIGHT);
        }
        // Refuses a load that these clients may not be asked for, before anything is started.
        RequestMix mix = new RequestMix(new SplittableRandom(options.seed), clients, options.heavyClient);
        options.phases.forEach(mix::start);
        return options;
    }

    private static List<Phase> phases(Map<String, String> given, int clients) {
        String scenario = given.getOrDefault("scenario", "steady");
        given.remove("scenario");
        boolean calm = scenario.equals("calm") || scenario.equals("burst");
        int rate = number(given, "rate", calm ? 100 : 10_000);
        List<String> rates = list(given, "rates", "2000,5000,10000,20000,50000");
        int seconds = number(given, "seconds", scenario.equals("step") ? 10 : 30);
        int warmup = number(given, "warmup", 5);
        if (rate < 1 || seconds < 1 || warmup < 0) {
            throw new IllegalArgumentException("rate and seconds must be above 0, warmup not below");
        }

        List<Phase> phases = new ArrayList<>();
        if (warmup > 0) {
            phases.add(phase("warmup", Phase.Focus.NORMAL, calm ? 5_000 : Math.min(rate, 5_000), warmup, 0));
        }
        switch (scenario) {
            case "calm", "steady" -> phases.add(phase(scenario, Phase.Focus.NORMAL, rate, seconds, SECOND));
            case "burst" -> {
                phases.add(phase("calm", Phase.Focus.NORMAL, rate, seconds, SECOND));
                // Straight out of the calm.
                phases.add(new Phase("burst", Phase.Focus.EVERY_CLIENT, 2L * clients, SECOND, 0));
            }
            case "one-pair" -> phases.add(phase(scenario, Phase.Focus.ONE_PAIR, rate, seconds, SECOND));
            case "one-client" -> phases.add(phase(scenario, Phase.Focus.ONE_CLIENT, rate, seconds, SECOND));
            case "step" -> rates.forEach(step -> phases.add(
                    phase("step " + step, Phase.Focus.NORMAL, Integer.parseInt(step), seconds, SECOND)));
            default -> throw new IllegalArgumentException("unknown scenario: " + scenario);
        }
        return phases;
    }

    private static Phase phase(String name, Phase.Focus focus, int rate, int seconds, long pauseNanos) {
        return new Phase(name, focus, (long) rate * seconds, seconds * SECOND, pauseNanos);
    }

    private static int number(Map<String, String> given, String key, int otherwise) {
        String value = given.remove(key);
        return value == null ? otherwise : Integer.parseInt(value);
    }

    private static List<String> list(Map<String, String> given, String key, String otherwise) {
        String value = given.remove(key);
        return Arrays.asList((value == null ? otherwise : value).split(","));
    }
}
