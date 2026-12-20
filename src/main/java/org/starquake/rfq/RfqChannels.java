package org.starquake.rfq;

import io.aeron.ChannelUri;
import io.aeron.CommonContext;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.IdleStrategy;

/**
 * The streams of the request for quote service, and how a request and its answers are tied together.
 *
 * <p>Aeron calls it a response channel. The client subscribes for answers first, and names that subscription in the channel
 * of its requests. The service names the request's image in the channel of its answers. So each session gets a stream of
 * its own back, and there is no address in any message that could point our answers at somebody else.
 */
public final class RfqChannels {
    public static final int REQUEST_STREAM_ID = 5001;
    public static final int ANSWER_STREAM_ID = 5002;

    /**
     * Aeron maps three terms for each stream and takes 16 MB for each unless told. With 32 connections that would be 1.5 GB
     * in each direction. Half a term may wait to be sent: 5,000 requests, and 2 MB of answers. So a client that sends as
     * many requests at once as its stream holds, and then pauses, loses no answer of up to three matches. With more
     * matches some may be dropped. 1 MB was tried, and lost a third of those answers with one match each.
     *
     * <p>The price: the driver's one thread takes and gives back this memory when a connection comes or goes, and sends
     * nothing meanwhile. With 32 at once that was 27 and 19 ms, against 5 and 6 ms with 1 MB.
     */
    private static final String ANSWER_TERM_LENGTH = "4m";
    private static final String REQUEST_TERM_LENGTH = "1m";
    /** If the system allows less, the driver prints a warning and goes on. */
    private static final int SOCKET_BUFFER_LENGTH = 2 * 1024 * 1024;
    private static final long MIN_PARK_NANOS = 1_000;
    /** Aeron's own is 1 ms, the whole of what a round trip may take. */
    private static final long MAX_PARK_NANOS = 100_000;

    private RfqChannels() {
    }

    /**
     * For the threads a request and its answer go through, the driver's and ours, at both ends. It gives up the core when
     * there is nothing to do, but looks again within about a tenth of a millisecond.
     */
    public static IdleStrategy idleStrategy() {
        return new BackoffIdleStrategy(10, 20, MIN_PARK_NANOS, MAX_PARK_NANOS);
    }

    /**
     * The driver for a process at either end. Aeron 1.46 calls response channels experimental, and its driver refuses them
     * unless told otherwise. So only the processes that ask and answer use this, and no process on the way of a price does.
     */
    public static MediaDriver.Context driverContext() {
        return new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .sharedIdleStrategy(idleStrategy())
                // When many ask at once, a datagram that does not fit has to be sent again.
                .socketSndbufLength(SOCKET_BUFFER_LENGTH)
                .socketRcvbufLength(SOCKET_BUFFER_LENGTH)
                .enableExperimentalFeatures(true)
                .dirDeleteOnShutdown(true);
    }

    /**
     * For the client.
     *
     * @param requestChannel the instance's
     * @param registrationId of the subscription for its answers, which must be open already
     */
    public static String requestsAnsweredOn(String requestChannel, long registrationId) {
        return withCorrelation(requestChannel, registrationId, REQUEST_TERM_LENGTH);
    }

    /**
     * For the service. Use an exclusive publication, one for each image.
     *
     * @param answerChannel      with {@code control-mode=response}
     * @param imageCorrelationId of the image that the requests arrive on
     */
    public static String answersTo(String answerChannel, long imageCorrelationId) {
        return withCorrelation(answerChannel, imageCorrelationId, ANSWER_TERM_LENGTH);
    }

    private static String withCorrelation(String channel, long id, String termLength) {
        ChannelUri uri = ChannelUri.parse(channel);
        uri.put(CommonContext.RESPONSE_CORRELATION_ID_PARAM_NAME, Long.toString(id));
        if (!uri.containsKey(CommonContext.TERM_LENGTH_PARAM_NAME)) {
            uri.put(CommonContext.TERM_LENGTH_PARAM_NAME, termLength);
        }
        return uri.toString();
    }
}
