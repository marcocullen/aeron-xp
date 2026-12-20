package org.starquake.control;

import org.starquake.config.ClientRecord;
import org.starquake.refdata.ClientTier;

import java.util.ArrayList;
import java.util.List;

/**
 * The clients there are when nothing has been saved. Always the same 5,000: 2% Platinum, 8% Gold, 30% Silver and 60%
 * Bronze, spread over the ids. The first four are one of each tier.
 */
final class StartingClients {
    static final int COUNT = 5_000;
    private static final long MAX_AMOUNT = 25_000_000;
    /** The tiers of 50 clients in a row, which then repeat. */
    private static final String TIERS = "PGSBBSBBSBBSBGBSBBSBBSBBSBGBSBBSBBSBSBGBSBBSBBSBBB";

    private StartingClients() {
    }

    static List<ClientRecord> all() {
        List<ClientRecord> clients = new ArrayList<>(COUNT);
        for (int id = 1; id <= COUNT; id++) {
            clients.add(client(id));
        }
        return clients;
    }

    private static ClientRecord client(int id) {
        ClientTier tier = switch (TIERS.charAt((id - 1) % TIERS.length())) {
            case 'P' -> ClientTier.PLATINUM;
            case 'G' -> ClientTier.GOLD;
            case 'S' -> ClientTier.SILVER;
            default -> ClientTier.BRONZE;
        };
        ClientRecord client = new ClientRecord();
        client.clientId = id;
        client.tierId = tier.id;
        client.name(tier.label + " client " + id);
        client.maxRequestsPerSecond = switch (tier) {
            case PLATINUM -> 1_000;
            case GOLD -> 500;
            case SILVER -> 100;
            default -> 50;
        };
        client.general.enabled = true;
        client.general.minSpreadTicks = 1;
        client.general.maxAmount = MAX_AMOUNT;
        return client;
    }
}
