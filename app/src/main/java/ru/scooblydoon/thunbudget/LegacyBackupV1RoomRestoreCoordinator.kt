package ru.scooblydoon.thunbudget

import java.time.Instant

/**
 * Bridges the still-supported v1 user archive into an already-live Room store.
 *
 * The adapter performs complete v1 validation and converts the archive to v2.
 * RoomBackupV2Coordinator then saves and verifies an app-private rollback image
 * before its repository replaces the current Room rows in one transaction.
 *
 * RoomBudgetBackupDataSource invokes this bridge for legacy v1 archives after
 * the verified first-start cutover. It never writes to the legacy store: the
 * converted v2 payload is applied through the same Room rollback coordinator
 * used by native v2 restores.
 */
internal class LegacyBackupV1RoomRestoreCoordinator(
    private val roomBackupV2Coordinator: RoomBackupV2Coordinator,
    private val now: () -> Instant = Instant::now
) {
    suspend fun restoreV1Backup(
        json: String
    ): LegacyBackupV1RoomManagedRestoreResult {
        val payload = LegacyBackupV1RoomAdapter.decode(json)
        val roomV2Json = LegacyBackupV1RoomAdapter.encodeToRoomBackupV2(payload, now())
        val managedRestore = roomBackupV2Coordinator.restoreBackup(roomV2Json)
        return LegacyBackupV1RoomManagedRestoreResult(
            managedRestore = managedRestore,
            importedSummary = payload.batch.summary
        )
    }
}

internal data class LegacyBackupV1RoomManagedRestoreResult(
    val managedRestore: RoomBackupV2ManagedRestoreResult,
    val importedSummary: LegacyRoomMigrationSummary
)
