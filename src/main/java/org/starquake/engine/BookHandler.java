package org.starquake.engine;

/** What happens to a pair's composite book once it is built: in time, pricing and publishing it. */
@FunctionalInterface
public interface BookHandler {
    /**
     * @param book reused for every pair, so read it before returning and keep no reference. A book with no prices means
     *             the pair can no longer be priced
     * @return false if the result could not be sent. The pair is then offered again, rebuilt from the latest quotes
     */
    boolean onBook(CompositeBook book);
}
