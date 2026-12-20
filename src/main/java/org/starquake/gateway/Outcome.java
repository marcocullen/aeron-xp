package org.starquake.gateway;

/** What became of a request that the page sent us. */
sealed interface Outcome {
    /** An instance has answered, with whatever status. */
    record Answered(QuoteAnswer answer) implements Outcome {
    }

    /** @param attempts 0 if there was no connection to any instance */
    record NoAnswer(int attempts) implements Outcome {
    }

    /**
     * We could not see it through ourselves.
     *
     * @param status of HTTP
     * @param text   for people
     */
    record Refused(int status, String text) implements Outcome {
    }
}
