package com.omacom.omawrite.data

data class LocalPageSnap(
    val path: String,
    val baseSha256: String,
    val dirty: Boolean,
    val deleted: Boolean,
    val hasConflict: Boolean,
    val deletedRemote: Boolean,
    val forceRecreate: Boolean,
) {
    companion object {
        fun fromPage(page: NotePage): LocalPageSnap = LocalPageSnap(
            path = page.path,
            baseSha256 = page.baseSha256,
            dirty = page.dirty,
            deleted = page.deleted,
            hasConflict = page.hasConflict,
            deletedRemote = page.deletedRemote,
            forceRecreate = page.forceRecreate,
        )
    }
}

data class RemotePageSnap(
    val path: String,
    val collection: String,
    val sha256: String,
)

// remoteCollections = RAW manifest names; collectionTombstones =
// executor-sanitized names. The asymmetry is current behaviour (row C04).
data class VaultIndex(
    val remoteCollections: Set<String>,
    val collectionTombstones: Set<String>,
)

enum class ConflictKind { DELETE_VS_EDIT, BOTH_EDITED }

enum class PushReason { FAST_FORWARD, LOCAL_ONLY_FRESH }

enum class DeleteLocalReason { LOCAL_DELETED_NO_REMOTE, REMOTE_DELETED_CLEAN, FRESH_CLEAN_TOMBSTONED }

enum class NoopReason { COLLECTION_TOMBSTONED_PULL, FRESH_ROW_GONE, FRESH_ROW_DELETED, NO_LOCAL_NO_REMOTE, ALREADY_IN_SYNC }

sealed interface PageDecision {
    val path: String

    data class Push(override val path: String, val reason: PushReason) : PageDecision
    data class RecreatePush(override val path: String, val forcePayload: Boolean = false) : PageDecision
    data class Pull(override val path: String) : PageDecision
    data class FetchConflict(override val path: String, val kind: ConflictKind) : PageDecision
    data class DeleteRemote(override val path: String) : PageDecision
    data class DeleteLocal(override val path: String, val reason: DeleteLocalReason) : PageDecision
    data class MarkDeletedRemote(override val path: String, val write: Boolean) : PageDecision
    data class MarkCleanSynced(override val path: String, val remoteSha256: String) : PageDecision
    data class SkipPendingConflict(override val path: String) : PageDecision
    data class Noop(override val path: String, val reason: NoopReason) : PageDecision
    data class NeedsFreshLocalRead(override val path: String) : PageDecision
}

sealed interface CollectionDecision {
    data class EnsureCollection(val rawName: String) : CollectionDecision
    data class DeleteCollection(val name: String) : CollectionDecision
    data class PushCollection(val name: String) : CollectionDecision
}

data class CollectionPlan(
    val decisions: List<CollectionDecision>,
    val remoteCollectionNames: Set<String>,
)

object SyncDecide {
    fun decidePage(
        path: String,
        local: LocalPageSnap?,
        remote: RemotePageSnap?,
        tombstoneMs: Long,
        vault: VaultIndex,
        localSha256: String,
    ): PageDecision {
        if (local?.hasConflict == true) return PageDecision.SkipPendingConflict(path)

        if (local != null && local.deleted) {
            return when {
                remote == null -> PageDecision.DeleteLocal(path, DeleteLocalReason.LOCAL_DELETED_NO_REMOTE)
                remote.sha256 != local.baseSha256 -> PageDecision.FetchConflict(path, ConflictKind.DELETE_VS_EDIT)
                else -> PageDecision.DeleteRemote(path)
            }
        }

        if (remote == null && local != null && !local.dirty && tombstoneMs > 0) {
            return PageDecision.DeleteLocal(path, DeleteLocalReason.REMOTE_DELETED_CLEAN)
        }

        if (local == null && remote != null) {
            return if (remote.collection in vault.collectionTombstones &&
                remote.collection !in vault.remoteCollections
            ) {
                PageDecision.Noop(path, NoopReason.COLLECTION_TOMBSTONED_PULL)
            } else {
                PageDecision.Pull(path)
            }
        }

        if (local != null && remote == null) return PageDecision.NeedsFreshLocalRead(path)

        if (local == null && remote == null) return PageDecision.Noop(path, NoopReason.NO_LOCAL_NO_REMOTE)

        val l = local ?: return PageDecision.Noop(path, NoopReason.NO_LOCAL_NO_REMOTE)
        val r = remote ?: return PageDecision.Noop(path, NoopReason.NO_LOCAL_NO_REMOTE)

        if (localSha256 == r.sha256) {
            return if (l.dirty || l.deletedRemote || l.forceRecreate || l.baseSha256 != r.sha256) {
                PageDecision.MarkCleanSynced(path, r.sha256)
            } else {
                PageDecision.Noop(path, NoopReason.ALREADY_IN_SYNC)
            }
        }
        if (!l.dirty) return PageDecision.Pull(path)
        if (r.sha256 == l.baseSha256) return PageDecision.Push(path, PushReason.FAST_FORWARD)
        return PageDecision.FetchConflict(path, ConflictKind.BOTH_EDITED)
    }

    fun decideLocalOnlyFresh(
        path: String,
        fresh: LocalPageSnap?,
        tombstoneMs: Long,
    ): PageDecision {
        if (fresh == null) return PageDecision.Noop(path, NoopReason.FRESH_ROW_GONE)
        if (fresh.deleted) return PageDecision.Noop(path, NoopReason.FRESH_ROW_DELETED)
        if (fresh.hasConflict) return PageDecision.SkipPendingConflict(path)

        if (tombstoneMs > 0 && !fresh.forceRecreate) {
            return if (fresh.dirty) {
                // hasConflict already returned above, so today's
                // `!deletedRemote || conflictRemoteContent != null` reduces here.
                PageDecision.MarkDeletedRemote(path, write = !fresh.deletedRemote)
            } else {
                PageDecision.DeleteLocal(path, DeleteLocalReason.FRESH_CLEAN_TOMBSTONED)
            }
        }
        if (tombstoneMs > 0 && fresh.forceRecreate) {
            return PageDecision.RecreatePush(path, forcePayload = false)
        }
        return PageDecision.Push(path, PushReason.LOCAL_ONLY_FRESH)
    }

    fun decideCollections(
        remoteCollectionNamesRaw: List<String>,
        sanitizedCollectionTombstones: List<String>,
        localCollections: List<String>,
    ): CollectionPlan {
        val remoteSet = LinkedHashSet<String>()
        val decisions = mutableListOf<CollectionDecision>()

        for (raw in remoteCollectionNamesRaw) {
            if (raw.isBlank()) continue
            remoteSet += raw
            decisions += CollectionDecision.EnsureCollection(raw)
        }
        for (name in sanitizedCollectionTombstones) {
            if (name !in remoteSet) decisions += CollectionDecision.DeleteCollection(name)
        }
        val tombSet = sanitizedCollectionTombstones.toSet()
        for (local in localCollections) {
            if (local !in remoteSet && local !in tombSet) {
                decisions += CollectionDecision.PushCollection(local)
            }
        }
        return CollectionPlan(decisions, remoteSet)
    }
}
