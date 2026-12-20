package org.starquake.gateway;

import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.starquake.codec.DecodeResult;
import org.starquake.config.ClientRecord;
import org.starquake.config.ClientRecordCodec;
import org.starquake.config.OverlayProblem;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * Who can be asked as: the name and tier of every client that the control service has told us of. What the desk has set for
 * them stays out of it, because it is not for a client to see. One thread writes, any may read.
 */
final class ClientNames implements FragmentHandler {
    /** In one answer. */
    static final int MOST = 50;
    private static final int FRAGMENT_LIMIT = 50;

    /** In the shape of {@code clients} in {@code dashboard/sample-rfq.json}. */
    record Found(int total, int matched, List<Tier> tiers, List<Pair> pairs, List<Client> clients) {
    }

    record Tier(int id, String label) {
    }

    record Pair(String symbol, long tickUnits) {
    }

    record Client(int id, String name, int tier) {
    }

    private record Known(Client client, String searched, long revision) {
    }

    private final List<Tier> tiers = new ArrayList<>();
    private final List<Pair> pairs = new ArrayList<>();
    private final ClientRecordCodec codec = new ClientRecordCodec();
    private final ClientRecord record = new ClientRecord();
    private final ConcurrentNavigableMap<Integer, Known> byId = new ConcurrentSkipListMap<>();

    ClientNames(PairRegistry registry) {
        for (ClientTier tier : ClientTier.values()) {
            if (tier != ClientTier.HOUSE) {
                tiers.add(new Tier(tier.id, tier.label));
            }
        }
        for (int pairId = 1; pairId <= registry.maxPairId(); pairId++) {
            pairs.add(new Pair(registry.symbol(pairId), registry.tickUnits(pairId)));
        }
    }

    int poll(Subscription records) {
        return records.poll(this, FRAGMENT_LIMIT);
    }

    /** The whole list comes again every 5 seconds, so most are nothing new. */
    @Override
    public void onFragment(DirectBuffer buffer, int offset, int length, Header header) {
        if (codec.decode(buffer, offset, length, record) != DecodeResult.OK || record.check() != OverlayProblem.NONE) {
            return;
        }
        Known known = byId.get(record.clientId);
        if (known == null || known.revision < record.revision) {
            String name = record.name();
            byId.put(record.clientId, new Known(new Client(record.clientId, name, record.tierId),
                    name.toLowerCase(Locale.ROOT), record.revision));
        }
    }

    /** Those whose name contains the text, in any case, or whose id it is. Lowest id first. */
    Found find(String text) {
        String wanted = text.strip().toLowerCase(Locale.ROOT);
        List<Client> first = new ArrayList<>();
        int total = 0;
        int matched = 0;
        for (Known known : byId.values()) {
            total++;
            if (known.searched.contains(wanted) || wanted.equals(String.valueOf(known.client.id))) {
                matched++;
                if (first.size() < MOST) {
                    first.add(known.client);
                }
            }
        }
        return new Found(total, matched, tiers, pairs, first);
    }
}
