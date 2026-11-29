package app.aaps.database.transactions

import app.aaps.database.entities.TemporaryTarget
import app.aaps.database.entities.interfaces.end

/**
 * Replace the running temporary target with a longer one from (almost) the same start.
 *
 * The running target is ended at [now], and [temporaryTarget] is inserted as it is, without ending anything at
 * its own start. Its start is in the past, inside the running target, so the history shows both, in order:
 * the old one ending at [now] and the new one from the old start for the whole new length.
 */
class ExtendCurrentTemporaryTargetTransaction(
    private val temporaryTarget: TemporaryTarget,
    private val now: Long
) : Transaction<ExtendCurrentTemporaryTargetTransaction.TransactionResult>() {

    override suspend fun run(): TransactionResult {
        val result = TransactionResult()
        val current = database.temporaryTargetDao.getTemporaryTargetActiveAtLegacy(now)
        if (current != null) {
            current.end = now
            database.temporaryTargetDao.updateExistingEntry(current)
            result.updated.add(current)
        }
        database.temporaryTargetDao.insertNewEntry(temporaryTarget)
        result.inserted.add(temporaryTarget)
        return result
    }

    class TransactionResult {

        val inserted = mutableListOf<TemporaryTarget>()
        val updated = mutableListOf<TemporaryTarget>()
    }
}
