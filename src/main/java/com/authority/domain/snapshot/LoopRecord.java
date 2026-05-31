package com.authority.domain.snapshot;

/**
 * One remembered loop — the player's "memory" of a death they were returned from. Held in-memory only
 * (cleared on relog), surfaced by {@code /matrix history}. Faithful to Subaru carrying the weight of
 * each Return: the Domain's toll is the accumulating recollection of how you keep dying.
 *
 * @param loopNumber which return this was (1-based, within the current Matrix)
 * @param day        the in-game day the death happened on
 * @param burden     the mental burden at the moment of the loop
 * @param cause      the death cause, already styled (plain text)
 */
public record LoopRecord(int loopNumber, long day, double burden, String cause) {
}
