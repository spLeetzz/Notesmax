package com.omacom.omawrite.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM decision-table tests for [SyncDecide] — S30 packet §7 (49 rows:
 * P01–P32 for `decidePage`, F01–F11 for `decideLocalOnlyFresh`,
 * C01–C06 for `decideCollections`).
 *
 * Every expectation is traced to the packet pseudocode (§3–§5 check
 * order) mirroring the pre-extraction `SyncEngine.syncAll` branches
 * (§1.2). This is characterisation of current behaviour, quirks
 * included: ◆ rows are named `characterisation…` and cite the line.
 * Executor IO (fetch-null, push outcomes, DELETE codes, counters) is
 * not decidable from snapshots — see packet §6.2/§9.10; the
 * fetch-failure counter asymmetry is pinned here only as far as the
 * decision kind that selects it (`DELETE_VS_EDIT` counts a conflict
 * even on fetch-null, `BOTH_EDITED` only on fetch success).
 *
 * Rows are encoded against the landed `SyncDecide.kt` API, which is
 * field-for-field the packet §2 API (no mapping deviations):
 * `LocalPageSnap(path, baseSha256, dirty, deleted, hasConflict,
 * deletedRemote, forceRecreate)`, `RemotePageSnap(path, collection,
 * sha256)`, `VaultIndex(remoteCollections, collectionTombstones)`.
 *
 * Follow-up rows T01–T04 (below, after C06) pin C92 claim-4
 * collections timing: the timing fix landed EXECUTOR-side in
 * `SyncEngine` (two-phase decide: ensures/deletes from an empty
 * local list, then re-read `listCollections()` and decide posts) —
 * `SyncDecide` itself is unchanged and still compares raw names, so
 * the same-sync ensure+post is pinned here as the two decider
 * inputs the executor now produces. Executor IO (the re-read, the
 * POST) remains untestable on the JVM (§9.10).
 */
private const val PATH = "Inbox/a.md"

private val defaultVault = VaultIndex(
    remoteCollections = setOf("Inbox"),
    collectionTombstones = emptySet(),
)

class SyncDecideTest {

    private fun local(
        path: String = PATH,
        baseSha: String = "B",
        dirty: Boolean = false,
        deleted: Boolean = false,
        hasConflict: Boolean = false,
        deletedRemote: Boolean = false,
        forceRecreate: Boolean = false,
    ) = LocalPageSnap(
        path = path,
        baseSha256 = baseSha,
        dirty = dirty,
        deleted = deleted,
        hasConflict = hasConflict,
        deletedRemote = deletedRemote,
        forceRecreate = forceRecreate,
    )

    private fun remote(
        path: String = PATH,
        collection: String = "Inbox",
        sha: String = "R",
    ) = RemotePageSnap(path = path, collection = collection, sha256 = sha)

    private fun decidePage(
        local: LocalPageSnap?,
        remote: RemotePageSnap?,
        tombstoneMs: Long = 0L,
        vault: VaultIndex = defaultVault,
        localSha256: String = "L",
    ): PageDecision = SyncDecide.decidePage(PATH, local, remote, tombstoneMs, vault, localSha256)

    private fun decideFresh(fresh: LocalPageSnap?, tombstoneMs: Long): PageDecision =
        SyncDecide.decideLocalOnlyFresh(PATH, fresh, tombstoneMs)

    // ---- decidePage: pending-conflict preemption (§3 step 1, SyncEngine:294) ----

    @Test
    fun p01_hasConflictPreemptsMarkCleanSynced() {
        // §3.1 before §3.7 identical-sha: conflict row waits for resolver.
        assertEquals(
            PageDecision.SkipPendingConflict(PATH),
            decidePage(local(hasConflict = true, dirty = true), remote(sha = "L"), localSha256 = "L"),
        )
    }

    @Test
    fun p02_hasConflictPreemptsDeleteVsEdit() {
        // §3.1 before §3.2 deleted branch (SyncEngine:300).
        assertEquals(
            PageDecision.SkipPendingConflict(PATH),
            decidePage(local(hasConflict = true, deleted = true), remote(sha = "R")),
        )
    }

    @Test
    fun p03_hasConflictPreemptsFreshRead() {
        // §3.1: no NeedsFreshLocalRead even with a tombstone present.
        assertEquals(
            PageDecision.SkipPendingConflict(PATH),
            decidePage(local(hasConflict = true, dirty = true), null, tombstoneMs = 5L),
        )
    }

    // ---- decidePage: locally deleted (§3 step 2, SyncEngine:300-346) ----

    @Test
    fun p04_deletedRemoteChangedFetchesDeleteVsEditConflict() {
        assertEquals(
            PageDecision.FetchConflict(PATH, ConflictKind.DELETE_VS_EDIT),
            decidePage(local(deleted = true), remote(sha = "R")),
        )
    }

    @Test
    fun p05_deletedRemoteUnchangedDeletesRemote() {
        assertEquals(
            PageDecision.DeleteRemote(PATH),
            decidePage(local(deleted = true), remote(sha = "B")),
        )
    }

    @Test
    fun p06_deletedNoRemoteWithTombstoneHardDeletesLocal() {
        assertEquals(
            PageDecision.DeleteLocal(PATH, DeleteLocalReason.LOCAL_DELETED_NO_REMOTE),
            decidePage(local(deleted = true), null, tombstoneMs = 5L),
        )
    }

    @Test
    fun p07_deletedNoRemoteHardDeletesLocal() {
        assertEquals(
            PageDecision.DeleteLocal(PATH, DeleteLocalReason.LOCAL_DELETED_NO_REMOTE),
            decidePage(local(deleted = true), null, tombstoneMs = 0L),
        )
    }

    // ---- decidePage: snapshot-clean + tombstone (§3 step 3, SyncEngine:349-352) ----

    @Test
    fun p08_cleanNoRemoteTombstoneHardDeletesLocal() {
        assertEquals(
            PageDecision.DeleteLocal(PATH, DeleteLocalReason.REMOTE_DELETED_CLEAN),
            decidePage(local(), null, tombstoneMs = 5L),
        )
    }

    @Test
    fun characterisation_p09_cleanForceRecreateTombstoneHardDeletes() {
        // ◆ §3.3 before §3.5/§4.5 (SyncEngine:349): snapshot-clean +
        // forceRecreate hard-deletes; Keep-mine always pairs
        // forceRecreate with dirty=true (OmawriteApp:406), so the
        // canonical recreate flow still reaches stage 2 (F07).
        assertEquals(
            PageDecision.DeleteLocal(PATH, DeleteLocalReason.REMOTE_DELETED_CLEAN),
            decidePage(local(forceRecreate = true), null, tombstoneMs = 5L),
        )
    }

    // ---- decidePage: local-only route (§3 step 5, SyncEngine:368) ----

    @Test
    fun p10_cleanNoRemoteNoTombstoneNeedsFreshRead() {
        assertEquals(
            PageDecision.NeedsFreshLocalRead(PATH),
            decidePage(local(), null, tombstoneMs = 0L),
        )
    }

    @Test
    fun p11_dirtyNoRemoteNoTombstoneNeedsFreshRead() {
        assertEquals(
            PageDecision.NeedsFreshLocalRead(PATH),
            decidePage(local(dirty = true), null, tombstoneMs = 0L),
        )
    }

    @Test
    fun p12_dirtyNoRemoteTombstoneNeedsFreshRead() {
        // Marking is stage-2's job (F04), not this step's.
        assertEquals(
            PageDecision.NeedsFreshLocalRead(PATH),
            decidePage(local(dirty = true), null, tombstoneMs = 5L),
        )
    }

    @Test
    fun p13_dirtyForceRecreateNoRemoteTombstoneNeedsFreshRead() {
        // Stage 2 -> RecreatePush (F07).
        assertEquals(
            PageDecision.NeedsFreshLocalRead(PATH),
            decidePage(local(dirty = true, forceRecreate = true), null, tombstoneMs = 5L),
        )
    }

    // ---- decidePage: pull-only (§3 step 4, SyncEngine:357-365) ----

    @Test
    fun p14_noLocalRemotePulls() {
        assertEquals(
            PageDecision.Pull(PATH),
            decidePage(null, remote(collection = "Inbox")),
        )
    }

    @Test
    fun p15_noLocalTombstonedCollectionSkipsPull() {
        // Tombstoned and not live -> silent skip (SyncEngine:358).
        assertEquals(
            PageDecision.Noop(PATH, NoopReason.COLLECTION_TOMBSTONED_PULL),
            decidePage(
                null,
                remote(collection = "Old"),
                vault = VaultIndex(
                    remoteCollections = setOf("Inbox"),
                    collectionTombstones = setOf("Old"),
                ),
            ),
        )
    }

    @Test
    fun p16_noLocalTombstonedButLiveCollectionPulls() {
        // Live wins over the tombstone (SyncEngine:358).
        assertEquals(
            PageDecision.Pull(PATH),
            decidePage(
                null,
                remote(collection = "Old"),
                vault = VaultIndex(
                    remoteCollections = setOf("Inbox", "Old"),
                    collectionTombstones = setOf("Old"),
                ),
            ),
        )
    }

    @Test
    fun p17_noLocalNoRemoteIsNoop() {
        // Unreachable via allPaths (SyncEngine:282); totality pin.
        assertEquals(
            PageDecision.Noop(PATH, NoopReason.NO_LOCAL_NO_REMOTE),
            decidePage(null, null, tombstoneMs = 5L),
        )
    }

    @Test
    fun characterisation_p18_negativeTombstoneTreatedAsAbsent() {
        // ◆ Only `> 0` counts as present (§3 step 3): -1 falls through
        // to the fresh-read route like 0.
        assertEquals(
            PageDecision.NeedsFreshLocalRead(PATH),
            decidePage(local(), null, tombstoneMs = -1L),
        )
    }

    // ---- decidePage: both present, identical sha (§3 step 7, SyncEngine:425-443) ----

    @Test
    fun p19_dirtyIdenticalShaMarksCleanSynced() {
        assertEquals(
            PageDecision.MarkCleanSynced(PATH, "L"),
            decidePage(local(dirty = true, baseSha = "B"), remote(sha = "L"), localSha256 = "L"),
        )
    }

    @Test
    fun p20_deletedRemoteIdenticalShaMarksCleanSynced() {
        assertEquals(
            PageDecision.MarkCleanSynced(PATH, "L"),
            decidePage(
                local(deletedRemote = true, baseSha = "L"),
                remote(sha = "L"),
                localSha256 = "L",
            ),
        )
    }

    @Test
    fun p21_forceRecreateIdenticalShaMarksCleanSynced() {
        // B52 D-b guard in the identical-sha conditional write (SyncEngine:429).
        assertEquals(
            PageDecision.MarkCleanSynced(PATH, "L"),
            decidePage(
                local(forceRecreate = true, baseSha = "L"),
                remote(sha = "L"),
                localSha256 = "L",
            ),
        )
    }

    @Test
    fun p22_cleanBaseBehindIdenticalShaMarksCleanSynced() {
        // Base advances to the remote sha; no flag needs clearing.
        assertEquals(
            PageDecision.MarkCleanSynced(PATH, "L"),
            decidePage(local(baseSha = "B"), remote(sha = "L"), localSha256 = "L"),
        )
    }

    @Test
    fun p23_cleanIdenticalShaIsAlreadyInSync() {
        assertEquals(
            PageDecision.Noop(PATH, NoopReason.ALREADY_IN_SYNC),
            decidePage(local(baseSha = "L"), remote(sha = "L"), localSha256 = "L"),
        )
    }

    @Test
    fun p24_bothPresentIgnoresTombstone() {
        // §3.7: the tombstone is never consulted when both sides exist.
        assertEquals(
            PageDecision.MarkCleanSynced(PATH, "L"),
            decidePage(
                local(dirty = true, baseSha = "B"),
                remote(sha = "L"),
                tombstoneMs = 5L,
                localSha256 = "L",
            ),
        )
    }

    // ---- decidePage: both present, diverged (§3 step 7, SyncEngine:445-474) ----

    @Test
    fun characterisation_p25_cleanRowPullsEvenWhenRemoteEqualsBase() {
        // ◆ `!dirty` is checked BEFORE the remote==base FF-push test
        // (SyncEngine:445 before :452): a clean-flagged row never
        // pushes here even though remote == base would allow it.
        assertEquals(
            PageDecision.Pull(PATH),
            decidePage(local(baseSha = "R"), remote(sha = "R"), localSha256 = "L"),
        )
    }

    @Test
    fun p26_cleanRemoteAheadPulls() {
        assertEquals(
            PageDecision.Pull(PATH),
            decidePage(local(baseSha = "B"), remote(sha = "R"), localSha256 = "L"),
        )
    }

    @Test
    fun p27_dirtyRemoteEqualsBasePushesFastForward() {
        assertEquals(
            PageDecision.Push(PATH, PushReason.FAST_FORWARD),
            decidePage(local(dirty = true, baseSha = "R"), remote(sha = "R"), localSha256 = "L"),
        )
    }

    @Test
    fun p28_dirtyBothEditedFetchesConflict() {
        assertEquals(
            PageDecision.FetchConflict(PATH, ConflictKind.BOTH_EDITED),
            decidePage(local(dirty = true, baseSha = "B"), remote(sha = "R"), localSha256 = "L"),
        )
    }

    @Test
    fun p29_dirtyNeverSyncedFetchesConflict() {
        // base "" (never synced) never equals the remote sha.
        assertEquals(
            PageDecision.FetchConflict(PATH, ConflictKind.BOTH_EDITED),
            decidePage(local(dirty = true, baseSha = ""), remote(sha = "R"), localSha256 = "L"),
        )
    }

    @Test
    fun p30_identicalShaPreemptsFastForwardPush() {
        // §3.7: the identical-sha test precedes the dirty/push tests.
        assertEquals(
            PageDecision.MarkCleanSynced(PATH, "L"),
            decidePage(local(dirty = true, baseSha = "L"), remote(sha = "L"), localSha256 = "L"),
        )
    }

    @Test
    fun characterisation_p31_bothPresentPullIgnoresCollectionTombstone() {
        // ◆ No collection-tombstone guard in the both-present branch
        // (asymmetry vs P15, pinned): local exists, so the P15 skip
        // never applies and `!dirty` pulls.
        assertEquals(
            PageDecision.Pull(PATH),
            decidePage(
                local(baseSha = "B"),
                remote(sha = "R", collection = "Old"),
                vault = VaultIndex(
                    remoteCollections = setOf("Inbox"),
                    collectionTombstones = setOf("Old"),
                ),
                localSha256 = "L",
            ),
        )
    }

    @Test
    fun p32_bothPresentForceRecreateStillFastForwardPushes() {
        // forceRecreate is irrelevant both-present: never RecreatePush here.
        assertEquals(
            PageDecision.Push(PATH, PushReason.FAST_FORWARD),
            decidePage(
                local(dirty = true, baseSha = "R", forceRecreate = true),
                remote(sha = "R"),
                localSha256 = "L",
            ),
        )
    }

    // ---- decideLocalOnlyFresh (§4, SyncEngine:373-422) ----

    @Test
    fun f01_freshRowGoneIsNoop() {
        assertEquals(
            PageDecision.Noop(PATH, NoopReason.FRESH_ROW_GONE),
            decideFresh(null, tombstoneMs = 5L),
        )
    }

    @Test
    fun f02_freshRowDeletedIsNoop() {
        // B52 D-a (SyncEngine:374): silent, no counter.
        assertEquals(
            PageDecision.Noop(PATH, NoopReason.FRESH_ROW_DELETED),
            decideFresh(local(deleted = true, dirty = true), tombstoneMs = 5L),
        )
    }

    @Test
    fun f03_freshRowConflictSkipsPending() {
        // §4.3 before the §4.4 tombstone mark (B52 D-a, SyncEngine:375).
        assertEquals(
            PageDecision.SkipPendingConflict(PATH),
            decideFresh(local(hasConflict = true, dirty = true), tombstoneMs = 5L),
        )
    }

    @Test
    fun f04_freshDirtyTombstoneMarksDeletedRemoteWithWrite() {
        assertEquals(
            PageDecision.MarkDeletedRemote(PATH, write = true),
            decideFresh(local(dirty = true, deletedRemote = false), tombstoneMs = 5L),
        )
    }

    @Test
    fun f05_freshDirtyTombstoneMarksDeletedRemoteWithoutWrite() {
        // Set-once write skip; the executor still counts the conflict.
        assertEquals(
            PageDecision.MarkDeletedRemote(PATH, write = false),
            decideFresh(local(dirty = true, deletedRemote = true), tombstoneMs = 5L),
        )
    }

    @Test
    fun f06_freshCleanTombstoneHardDeletesLocal() {
        // Reachable only when the snapshot was dirty (cf. P09/P12):
        // stage 1 already hard-deleted a snapshot-clean row.
        assertEquals(
            PageDecision.DeleteLocal(PATH, DeleteLocalReason.FRESH_CLEAN_TOMBSTONED),
            decideFresh(local(), tombstoneMs = 5L),
        )
    }

    @Test
    fun f07_freshDirtyForceRecreateRecreatePushes() {
        // forcePayload stays false: server CAS is existence-guarded,
        // a race surfaces as 409-conflict instead of a forced write.
        assertEquals(
            PageDecision.RecreatePush(PATH, forcePayload = false),
            decideFresh(local(dirty = true, forceRecreate = true), tombstoneMs = 5L),
        )
    }

    @Test
    fun characterisation_f08_freshCleanForceRecreateRecreatePushes() {
        // ◆ Stage-2 in isolation (§4.5): the gate falls through on
        // forceRecreate regardless of dirty — asymmetric with the
        // snapshot step (P09), both pinned.
        assertEquals(
            PageDecision.RecreatePush(PATH, forcePayload = false),
            decideFresh(local(forceRecreate = true), tombstoneMs = 5L),
        )
    }

    @Test
    fun f09_freshDirtyNoTombstonePushes() {
        assertEquals(
            PageDecision.Push(PATH, PushReason.LOCAL_ONLY_FRESH),
            decideFresh(local(dirty = true), tombstoneMs = 0L),
        )
    }

    @Test
    fun f10_freshCleanNoTombstonePushes() {
        // Remote absent ⇒ push even when clean.
        assertEquals(
            PageDecision.Push(PATH, PushReason.LOCAL_ONLY_FRESH),
            decideFresh(local(baseSha = "B"), tombstoneMs = 0L),
        )
    }

    @Test
    fun f11_freshDirtyForceRecreateDeletedRemoteRecreatePushes() {
        // deletedRemote is irrelevant to the §4.5 gate; the push
        // clears the flags executor-side.
        assertEquals(
            PageDecision.RecreatePush(PATH, forcePayload = false),
            decideFresh(
                local(dirty = true, forceRecreate = true, deletedRemote = true),
                tombstoneMs = 5L,
            ),
        )
    }

    // ---- decideCollections (§5, SyncEngine:196-245) ----

    @Test
    fun c01_blankSkippedPerOccurrenceEnsures() {
        // Blank "  " enters neither the set nor the decisions
        // (SyncEngine:201); the duplicate "Inbox" ensures twice.
        assertEquals(
            CollectionPlan(
                decisions = listOf(
                    CollectionDecision.EnsureCollection("Inbox"),
                    CollectionDecision.EnsureCollection("Ideas"),
                    CollectionDecision.EnsureCollection("Inbox"),
                ),
                remoteCollectionNames = setOf("Inbox", "Ideas"),
            ),
            SyncDecide.decideCollections(
                listOf("Inbox", "Ideas", "  ", "Inbox"),
                emptyList(),
                emptyList(),
            ),
        )
    }

    @Test
    fun c02_tombstonedCollectionDeletedAfterEnsures() {
        assertEquals(
            CollectionPlan(
                decisions = listOf(
                    CollectionDecision.EnsureCollection("Inbox"),
                    CollectionDecision.DeleteCollection("Old"),
                ),
                remoteCollectionNames = setOf("Inbox"),
            ),
            SyncDecide.decideCollections(listOf("Inbox"), listOf("Old"), emptyList()),
        )
    }

    @Test
    fun c03_liveCollectionNotDeleted() {
        // Live wins (SyncEngine:227): "Ideas" is in the remote set.
        assertEquals(
            CollectionPlan(
                decisions = listOf(
                    CollectionDecision.EnsureCollection("Inbox"),
                    CollectionDecision.EnsureCollection("Ideas"),
                ),
                remoteCollectionNames = setOf("Inbox", "Ideas"),
            ),
            SyncDecide.decideCollections(listOf("Inbox", "Ideas"), listOf("Ideas"), emptyList()),
        )
    }

    @Test
    fun characterisation_c04_rawNameMissesSanitizedTombstone() {
        // ◆ remoteCollectionNames holds RAW names (SyncEngine:202)
        // while tombstones arrive sanitized (:220): "Ideas " !=
        // "Ideas", so the live-wins check misses and the delete fires.
        assertEquals(
            CollectionPlan(
                decisions = listOf(
                    CollectionDecision.EnsureCollection("Ideas "),
                    CollectionDecision.DeleteCollection("Ideas"),
                ),
                remoteCollectionNames = setOf("Ideas "),
            ),
            SyncDecide.decideCollections(listOf("Ideas "), listOf("Ideas"), emptyList()),
        )
    }

    @Test
    fun c05_onlyLocalOnlyCollectionIsPosted() {
        // Posts in input order (SyncEngine:235): Inbox/Ideas are
        // remote, Tombed is tombstoned, only LocalOnly is posted.
        assertEquals(
            CollectionPlan(
                decisions = listOf(
                    CollectionDecision.EnsureCollection("Inbox"),
                    CollectionDecision.EnsureCollection("Ideas"),
                    CollectionDecision.DeleteCollection("Tombed"),
                    CollectionDecision.PushCollection("LocalOnly"),
                ),
                remoteCollectionNames = setOf("Inbox", "Ideas"),
            ),
            SyncDecide.decideCollections(
                listOf("Inbox", "Ideas"),
                listOf("Tombed"),
                listOf("Inbox", "LocalOnly", "Tombed", "Ideas"),
            ),
        )
    }

    @Test
    fun c06_emptyInputsEmptyPlan() {
        assertEquals(
            CollectionPlan(decisions = emptyList(), remoteCollectionNames = emptySet()),
            SyncDecide.decideCollections(emptyList(), emptyList(), emptyList()),
        )
    }

    // ---- C92 claim-4 timing pins (fix landed executor-side) ----
    // ensureCollection sanitizes before inserting (OmawriteDb:166-172,
    // sanitizeSegment :656-660), so Ensure("Foo:Bar") creates local
    // "Foo-Bar" — a name ∉ raw remoteSet {"Foo:Bar"}. SyncEngine now
    // decides in two phases (SyncEngine:235-260): phase 1 with
    // localCollections=emptyList() executes ensures/deletes only;
    // phase 2 re-reads db.listCollections() and executes only the
    // PushCollection decisions — restoring the pre-extraction
    // same-sync POST (B91's single pre-read deferred it to next sync).
    // Each row below asserts both decider inputs the executor feeds.
    // C04 above is unaffected: the decider never sanitizes, so raw
    // "Ideas " still misses the sanitized tombstone "Ideas" and the
    // delete still fires in both phases (see T02).

    @Test
    fun characterisation_t01_colonNameEnsureThenSameSyncPost() {
        // C92 counterexample, phase 1 (local=emptyList): ensure only.
        assertEquals(
            CollectionPlan(
                decisions = listOf(CollectionDecision.EnsureCollection("Foo:Bar")),
                remoteCollectionNames = setOf("Foo:Bar"),
            ),
            SyncDecide.decideCollections(listOf("Foo:Bar"), emptyList(), emptyList()),
        )
        // Phase 2 (re-read contains ensured "Foo-Bar"): post same sync.
        assertEquals(
            CollectionPlan(
                decisions = listOf(
                    CollectionDecision.EnsureCollection("Foo:Bar"),
                    CollectionDecision.PushCollection("Foo-Bar"),
                ),
                remoteCollectionNames = setOf("Foo:Bar"),
            ),
            SyncDecide.decideCollections(listOf("Foo:Bar"), emptyList(), listOf("Foo-Bar")),
        )
    }

    @Test
    fun characterisation_t02_trailingSpaceTombstoneNeverPosts() {
        // C04 interaction: ensure inserts trimmed "Ideas", the delete
        // (tombstone ∉ raw remoteSet) removes it before the re-read.
        // Phase 2 with re-read []: ensure+delete again, no post.
        assertEquals(
            CollectionPlan(
                decisions = listOf(
                    CollectionDecision.EnsureCollection("Ideas "),
                    CollectionDecision.DeleteCollection("Ideas"),
                ),
                remoteCollectionNames = setOf("Ideas "),
            ),
            SyncDecide.decideCollections(listOf("Ideas "), listOf("Ideas"), emptyList()),
        )
        // Even if the re-read still contained "Ideas", the tombSet
        // guard excludes it from posts (SyncEngine:228-231 comment).
        assertEquals(
            CollectionPlan(
                decisions = listOf(
                    CollectionDecision.EnsureCollection("Ideas "),
                    CollectionDecision.DeleteCollection("Ideas"),
                ),
                remoteCollectionNames = setOf("Ideas "),
            ),
            SyncDecide.decideCollections(listOf("Ideas "), listOf("Ideas"), listOf("Ideas")),
        )
    }

    @Test
    fun characterisation_t03_doubleSpaceNameEnsureThenSameSyncPost() {
        // sanitizeSegment collapses \s+ -> "My Notes" on ensure.
        assertEquals(
            CollectionPlan(
                decisions = listOf(CollectionDecision.EnsureCollection("My  Notes")),
                remoteCollectionNames = setOf("My  Notes"),
            ),
            SyncDecide.decideCollections(listOf("My  Notes"), emptyList(), emptyList()),
        )
        assertEquals(
            CollectionPlan(
                decisions = listOf(
                    CollectionDecision.EnsureCollection("My  Notes"),
                    CollectionDecision.PushCollection("My Notes"),
                ),
                remoteCollectionNames = setOf("My  Notes"),
            ),
            SyncDecide.decideCollections(listOf("My  Notes"), emptyList(), listOf("My Notes")),
        )
    }

    @Test
    fun characterisation_t04_trailingSpaceNameEnsureThenSameSyncPost() {
        // No-tombstone sibling of C04/T02: ensure inserts trimmed
        // "Ideas"; phase-2 re-read posts it same sync.
        assertEquals(
            CollectionPlan(
                decisions = listOf(CollectionDecision.EnsureCollection("Ideas ")),
                remoteCollectionNames = setOf("Ideas "),
            ),
            SyncDecide.decideCollections(listOf("Ideas "), emptyList(), emptyList()),
        )
        assertEquals(
            CollectionPlan(
                decisions = listOf(
                    CollectionDecision.EnsureCollection("Ideas "),
                    CollectionDecision.PushCollection("Ideas"),
                ),
                remoteCollectionNames = setOf("Ideas "),
            ),
            SyncDecide.decideCollections(listOf("Ideas "), emptyList(), listOf("Ideas")),
        )
    }
}
