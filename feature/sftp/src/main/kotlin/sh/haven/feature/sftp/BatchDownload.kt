package sh.haven.feature.sftp

/** One file a batch download will write, with the MIME type it gets in the destination. */
internal data class BatchDownloadTarget(
    val entry: SftpEntry,
    val mimeType: String,
)

/**
 * What a batch download of a multi-selection (#962) will write: one document
 * per [targets] entry into the single directory the user picked, plus how
 * many selected entries were skipped.
 */
internal data class BatchDownloadPlan(
    val targets: List<BatchDownloadTarget>,
    /** Selected entries that were directories, and therefore skipped. */
    val skippedDirectories: Int,
) {
    val isEmpty: Boolean get() = targets.isEmpty()

    /** Sum of the target sizes, for reporting. Backends that don't know a size contribute 0. */
    val totalBytes: Long get() = targets.sumOf { it.entry.size.coerceAtLeast(0L) }
}

/**
 * Plan a batch download over [entries] — the current selection, in listing
 * order.
 *
 * Directories are skipped: the destination is one picked directory, and
 * recursing into an arbitrary remote tree is [walkPasteLeaves]' job (paste),
 * not a download's. Skipping is reported through
 * [BatchDownloadPlan.skippedDirectories] so the UI can say why fewer files
 * arrived than were selected.
 *
 * [mimeOf] resolves each entry's download MIME type — the caller passes the
 * same resolver the single-file download uses, so a batch download indexes in
 * Gallery / music apps identically (#816).
 */
internal fun planBatchDownload(
    entries: List<SftpEntry>,
    mimeOf: (SftpEntry) -> String,
): BatchDownloadPlan {
    val targets = entries.filterNot { it.isDirectory }.map { BatchDownloadTarget(it, mimeOf(it)) }
    return BatchDownloadPlan(targets = targets, skippedDirectories = entries.size - targets.size)
}