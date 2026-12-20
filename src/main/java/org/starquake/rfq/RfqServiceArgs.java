package org.starquake.rfq;

/**
 * What an instance is told at its start.
 *
 * @param instanceId       above 0, and different from every other instance's
 * @param clientChannel    joins the engine's, for the streams of the four tiers
 * @param configChannel    joins the control service's, for the clients and their overlays
 * @param instancesChannel to the control service: which clients we have
 * @param requestChannel   where clients send their requests
 * @param answerChannel    with {@code control-mode=response}, and a control address of this instance
 * @param observationChannel the address of the observation service
 * @param clocksCompare    whether the vendor, the feed handler and the engine run on this machine, or on ones with the same
 *                         time, so that their times mean something next to ours
 */
public record RfqServiceArgs(int instanceId, String clientChannel, String configChannel, String instancesChannel,
                             String requestChannel, String answerChannel, String observationChannel,
                             boolean clocksCompare) {
    static final String USAGE = "usage: RfqServiceMain <instanceId> <clientChannel> <configChannel> <instancesChannel>"
            + " <requestChannel> <answerChannel> <observationChannel> <clocksCompare>\n"
            + "clocksCompare is true if everything from the vendor on runs on this machine, and false otherwise";

    public RfqServiceArgs {
        if (instanceId <= 0) {
            throw new IllegalArgumentException("instance id must be above 0: " + instanceId);
        }
    }

    /** @throws IllegalArgumentException if they make no sense */
    static RfqServiceArgs parse(String... args) {
        if (args.length != 8) {
            throw new IllegalArgumentException("8 arguments expected, not " + args.length);
        }
        boolean clocksCompare = switch (args[7]) {
            case "true" -> true;
            case "false" -> false;
            // To guess would show times that mean nothing.
            default -> throw new IllegalArgumentException("clocksCompare must be true or false: " + args[7]);
        };
        return new RfqServiceArgs(Integer.parseInt(args[0]), args[1], args[2], args[3], args[4], args[5], args[6],
                clocksCompare);
    }
}
