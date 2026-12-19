package org.starquake.config;

/**
 * What the desk has set, as the pricing thread sees it. Only that thread may call this. Values change only inside
 * {@link #applyChanges}, so never halfway through a price.
 */
public interface ProductConfigs {
    /** Told about each change, on the pricing thread, once {@link #get} returns the new values. */
    @FunctionalInterface
    interface ChangeListener {
        /** @param config the object that {@link #get} returns. Read only */
        void onConfigChanged(TierConfig config);
    }

    /**
     * @param tierId a {@link org.starquake.refdata.ClientTier#id}
     * @return read only, and updated in place when it changes. Null while nothing has been heard for this pair and tier,
     *         in which case it must not be priced
     */
    TierConfig get(int pairId, int tierId);

    /**
     * Applies a limited number of waiting changes. Call it once per duty cycle. Never waits or allocates.
     *
     * @return how many were applied
     */
    int applyChanges(ChangeListener listener);
}
