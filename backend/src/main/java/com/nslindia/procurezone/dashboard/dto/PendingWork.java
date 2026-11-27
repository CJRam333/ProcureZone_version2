package com.nslindia.procurezone.dashboard.dto;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Dashboard "pending work" (UAT round 2, item D13). One tile = one number = one list: the tile's count is the
 * size of the list behind it, produced by the same method, so the two can never disagree.
 */
public final class PendingWork {

    private PendingWork() {
    }

    /**
     * @param key       stable id; also the list endpoint ({@code /dashboard/pending/{key}}) and page route
     * @param label     what the number counts, in the user's words
     * @param count     the pending number (never drafts / rejected / cancelled / completed)
     * @param clickable false for monitoring-only tiles (ADMIN): they show a number and open nothing
     */
    public record Tile(String key, String label, long count, boolean clickable) {
    }

    public record Summary(List<Tile> tiles) {
    }

    /**
     * One pending document.
     *
     * @param type    "INDENT" or "ISSUE_NOTE" (drives the detail-page link)
     * @param stage   where it is now, in words ("Waiting for Reporting Manager")
     * @param heldBy  who has to act next (a name, "Procurement", "Stores"), or a plain-language data problem
     *                such as "Reporting manager not set" - never blank, never hidden
     */
    public record Item(String type, Integer id, String number, String raiserName, LocalDateTime date,
            String stage, String heldBy) {
    }

    public record ListResult(Tile tile, List<Item> items) {
    }
}
