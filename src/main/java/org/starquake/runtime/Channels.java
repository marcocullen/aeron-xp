package org.starquake.runtime;

import io.aeron.Aeron;
import io.aeron.ChannelUri;
import io.aeron.CommonContext;

/** What we change in the channels we are given. */
public final class Channels {
    private Channels() {
    }

    /**
     * For a process that reads several streams of one channel. Aeron opens a socket for each subscription to port 0, and
     * a multi-destination cast sends every stream to every socket, so reading four tiers would make the publisher send
     * everything four times. Subscriptions with the same tag share a socket.
     *
     * @return the channel with a tag, if it is UDP and has none yet. Use the result for all the subscriptions
     */
    public static String onOneSocket(Aeron aeron, String channel) {
        ChannelUri uri = ChannelUri.parse(channel);
        if (uri.isUdp() && !uri.containsKey(CommonContext.TAGS_PARAM_NAME)) {
            uri.put(CommonContext.TAGS_PARAM_NAME, String.valueOf(aeron.nextCorrelationId()));
        }
        return uri.toString();
    }
}
