package org.starquake.rfq;

import io.aeron.ChannelUri;
import io.aeron.CommonContext;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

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

    private RfqChannels() {
    }

    /**
     * The driver for a process at either end. Aeron 1.46 calls response channels experimental, and its driver refuses them
     * unless told otherwise. So only the processes that ask and answer use this, and no process on the way of a price does.
     */
    public static MediaDriver.Context driverContext() {
        return new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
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
        return withCorrelation(requestChannel, registrationId);
    }

    /**
     * For the service. Use an exclusive publication, one for each image.
     *
     * @param answerChannel      with {@code control-mode=response}
     * @param imageCorrelationId of the image that the requests arrive on
     */
    public static String answersTo(String answerChannel, long imageCorrelationId) {
        return withCorrelation(answerChannel, imageCorrelationId);
    }

    private static String withCorrelation(String channel, long id) {
        ChannelUri uri = ChannelUri.parse(channel);
        uri.put(CommonContext.RESPONSE_CORRELATION_ID_PARAM_NAME, Long.toString(id));
        return uri.toString();
    }
}
