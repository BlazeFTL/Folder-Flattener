package com.example

import java.io.File
import java.io.IOException

enum class ActionType {
    FLATTEN_SUBFOLDER,
    PROMOTE_SINGLE_FILE,
    DELETE_EMPTY_FOLDER,
    ERROR
}

data class UntangleAction(
    val type: ActionType,
    val sourcePath: String,
    val destPath: String,
    val folderName: String,
    val description: String
)

data class UntangleSummary(
    val foldersProcessed: Int,
    val foldersFlattened: Int,
    val filesPromoted: Int,
    val foldersDeleted: Int,
    val actions: List<UntangleAction>,
    val logs: List<String>
)

object UntanglerEngine {

    private class Counters {
        var flattened = 0
        var promoted = 0
        var deleted = 0
    }

    private val protectedExact = setOf(
        "/storage", "/storage/emulated", "/storage/self", "/storage/self/primary",
        "/sdcard", "/mnt", "/mnt/sdcard", "/mnt/media_rw"
    )
    private val protectedPrefixes = listOf("/data", "/system", "/vendor", "/proc", "/sys", "/dev", "/etc")
    private val storageRootRegex = Regex("^/storage/(emulated/\\d+|[A-Za-z0-9-]+)$")
    private val androidDirRegex = Regex("^/storage/(emulated/\\d+|[A-Za-z0-9-]+)/Android(/.*)?$")

    fun isProtectedTarget(root: File): Boolean {
        val path = try {
            root.canonicalPath
        } catch (e: IOException) {
            root.absolutePath
        }.trimEnd('/')
        if (path.isEmpty()) return true
        if (path in protectedExact) return true
        if (protectedPrefixes.any { path == it || path.startsWith("$it/") }) return true
        if (storageRootRegex.matches(path)) return true
        if (androidDirRegex.matches(path)) return true
        return false
    }

    fun isSymlink(f: File): Boolean {
        return try {
            val parent = f.parentFile
            val canon = if (parent == null) f else File(parent.canonicalFile, f.name)
            canon.canonicalFile != canon.absoluteFile
        } catch (e: IOException) {
            true
        }
    }

    private fun splitName(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        return if (dot <= 0) name to "" else name.substring(0, dot) to name.substring(dot)
    }

    /**
     * Finds a unique filename in [parentDir] if [name] already exists, using numeric suffixing (e.g. file_1.mp4)
     */
    fun findUniqueFile(parentDir: File, name: String): File {
        var candidate = File(parentDir, name)
        if (!candidate.exists()) return candidate

        val (base, ext) = splitName(name)
        var counter = 1
        while (candidate.exists()) {
            candidate = File(parentDir, "${base}_$counter$ext")
            counter++
        }
        return candidate
    }

    private fun reserveUniqueName(taken: MutableSet<String>, name: String): String {
        var candidate = name
        if (taken.contains(candidate.lowercase())) {
            val (base, ext) = splitName(name)
            var counter = 1
            while (taken.contains(candidate.lowercase())) {
                candidate = "${base}_$counter$ext"
                counter++
            }
        }
        taken.add(candidate.lowercase())
        return candidate
    }

    private fun isHidden(f: File) = f.name.startsWith(".")

    private fun visibleSubDirs(dir: File): List<File> =
        (dir.listFiles() ?: emptyArray())
            .filter { it.isDirectory && !isHidden(it) && !isSymlink(it) }
            .sortedBy { it.name.lowercase() }

    private fun getAllFilesRecursively(dir: File): List<File> {
        val result = mutableListOf<File>()
        val children = (dir.listFiles() ?: return result).sortedBy { it.name.lowercase() }
        for (f in children) {
            if (isHidden(f)) continue
            if (f.isDirectory) {
                if (!isSymlink(f)) result.addAll(getAllFilesRecursively(f))
            } else if (f.isFile) {
                result.add(f)
            }
        }
        return result
    }

    private fun getSubdirectoriesBottomUp(dir: File): List<File> {
        val result = mutableListOf<File>()
        for (sub in visibleSubDirs(dir)) {
            result.addAll(getSubdirectoriesBottomUp(sub))
            result.add(sub)
        }
        return result
    }

    /** Preview helper: adds [dir] to [out] (bottom-up) when it would be empty after all its files move out. */
    private fun collectDeletableBottomUp(dir: File, out: MutableList<File>): Boolean {
        val children = dir.listFiles() ?: return false
        var empty = true
        for (c in children.sortedBy { it.name.lowercase() }) {
            when {
                isHidden(c) -> empty = false
                c.isDirectory -> {
                    if (isSymlink(c) || !collectDeletableBottomUp(c, out)) empty = false
                }
                c.isFile -> Unit
                else -> empty = false
            }
        }
        if (empty) out.add(dir)
        return empty
    }

    /**
     * Recursively computes the action list or executes them.
     */
    fun process(
        targetPath: String,
        isDryRun: Boolean,
        onProgress: ((current: Int, total: Int, currentFolder: String) -> Unit)? = null,
        onLog: ((String) -> Unit)? = null
    ): UntangleSummary {
        val rootDir = File(targetPath)
        val logs = mutableListOf<String>()
        val actions = mutableListOf<UntangleAction>()

        fun recordLog(msg: String) {
            logs.add(msg)
            onLog?.invoke(msg)
        }

        fun fail(msg: String): UntangleSummary {
            recordLog(msg)
            return UntangleSummary(0, 0, 0, 0, emptyList(), logs)
        }

        recordLog("Initial Directory: ${rootDir.absolutePath}")

        try {
            if (!rootDir.exists()) return fail("❌ ERROR: Target path does not exist!")
            if (!rootDir.isDirectory) return fail("❌ ERROR: Target path is a file, not a directory!")
            if (!rootDir.canRead()) return fail("❌ ERROR: Permission denied. Cannot read directory!")
            if (isProtectedTarget(rootDir)) {
                return fail("❌ ERROR: Refusing to run on a storage root or system folder. Pick a subfolder such as Download.")
            }
        } catch (e: Exception) {
            return fail("❌ ERROR checking root directory: ${e.localizedMessage ?: "Unknown error"}")
        }

        if (isDryRun) {
            recordLog("⏩ SAFE PREVIEW MODE ACTIVE — No files will be modified.")
        } else {
            recordLog("⚡ LIVE MODE ACTIVE — Moving files and organizing folders...")
        }

        val listed = try {
            rootDir.listFiles()
        } catch (e: Exception) {
            return fail("❌ ERROR: Failed to list directories in ${rootDir.name} due to security constraints. (${e.localizedMessage})")
        }
        if (listed == null) {
            return fail("❌ ERROR: Could not list '${rootDir.name}'. Check storage permission.")
        }

        val dList = listed
            .filter { it.isDirectory && !isHidden(it) && !isSymlink(it) }
            .sortedBy { it.name.lowercase() }

        val totalFolders = dList.size
        recordLog("Found $totalFolders subdirectories to inspect in ${rootDir.name}.")

        val counters = Counters()
        val rootTaken = listed.map { it.name.lowercase() }.toMutableSet()
        var foldersProcessed = 0

        for (d in dList) {
            foldersProcessed++
            onProgress?.invoke(foldersProcessed, totalFolders, d.name)
            try {
                processFolder(d, rootDir, isDryRun, rootTaken, actions, counters, ::recordLog)
            } catch (e: Exception) {
                recordLog("  ❌ Error processing '${d.name}': ${e.localizedMessage ?: e.javaClass.simpleName}")
            }
        }

        if (isDryRun) {
            recordLog("✨ Safe Preview Complete: 0 files modified on disk.")
            recordLog("   Calculated candidates: ${counters.promoted} files to promote, ${counters.deleted} folders to delete.")
        } else {
            recordLog("✨ Clean Sweep Complete! Successfully processed $foldersProcessed folders.")
            recordLog("   Moved ${counters.promoted} files and deleted ${counters.deleted} folders.")
        }

        return UntangleSummary(
            foldersProcessed = foldersProcessed,
            foldersFlattened = counters.flattened,
            filesPromoted = counters.promoted,
            foldersDeleted = counters.deleted,
            actions = actions,
            logs = logs
        )
    }

    private fun processFolder(
        d: File,
        rootDir: File,
        isDryRun: Boolean,
        rootTaken: MutableSet<String>,
        actions: MutableList<UntangleAction>,
        c: Counters,
        log: (String) -> Unit
    ) {
        if (!d.canRead()) {
            log("  ❌ Failed to inspect '${d.name}': Permission denied (Unreadable)")
            return
        }

        val entries = d.listFiles()
        if (entries == null) {
            log("  ❌ Failed to inspect '${d.name}': Could not list contents")
            return
        }

        val hasHidden = entries.any { isHidden(it) }
        val subDirs = visibleSubDirs(d)
        val dirTaken = entries.map { it.name.lowercase() }.toMutableSet()

        var previewFileCount = entries.count { it.isFile && !isHidden(it) }
        var previewOtherCount = entries.count { !isHidden(it) && !it.isFile && !(it.isDirectory && it in subDirs) }
        var previewSingleName: String? = entries.firstOrNull { it.isFile && !isHidden(it) }?.name

        if (subDirs.isNotEmpty()) {
            val subfolderFiles = mutableListOf<File>()
            for (subDir in subDirs) subfolderFiles.addAll(getAllFilesRecursively(subDir))

            for (fileItem in subfolderFiles) {
                if (isDryRun) {
                    val landed = reserveUniqueName(dirTaken, fileItem.name)
                    previewFileCount++
                    previewSingleName = landed
                    actions.add(
                        UntangleAction(
                            ActionType.FLATTEN_SUBFOLDER,
                            fileItem.absolutePath,
                            File(d, landed).absolutePath,
                            d.name,
                            "Unnest '${fileItem.name}' into parent folder '${d.name}/'"
                        )
                    )
                    log("  ⏩ [Preview] Would unnest file '${fileItem.name}' into ${d.name}/")
                } else {
                    try {
                        if (!fileItem.canRead() || !d.canWrite()) {
                            log("  ❌ Failed to move '${fileItem.name}': Access denied")
                            continue
                        }
                        val uniqueDest = findUniqueFile(d, fileItem.name)
                        actions.add(
                            UntangleAction(
                                ActionType.FLATTEN_SUBFOLDER,
                                fileItem.absolutePath,
                                uniqueDest.absolutePath,
                                d.name,
                                "Unnest '${fileItem.name}' into parent folder '${d.name}/'"
                            )
                        )
                        if (fileItem.renameTo(uniqueDest)) {
                            log("  ✔ Successfully unnested subfolder file: ${fileItem.name} into ${d.name}")
                        } else {
                            log("  ❌ Failed to move '${fileItem.name}': Rename failed")
                        }
                    } catch (e: Exception) {
                        log("  ❌ Error moving '${fileItem.name}': ${e.localizedMessage}")
                    }
                }
            }

            if (isDryRun) {
                val deletable = mutableListOf<File>()
                for (subDir in subDirs) {
                    if (!collectDeletableBottomUp(subDir, deletable)) previewOtherCount++
                }
                for (sub in deletable) {
                    actions.add(
                        UntangleAction(
                            ActionType.DELETE_EMPTY_FOLDER,
                            sub.absolutePath,
                            "",
                            d.name,
                            "Delete empty subfolder: ${sub.name}"
                        )
                    )
                    c.flattened++
                    log("  ⏩ [Preview] Would delete empty subfolder '${sub.name}'")
                }
            } else {
                val bottomUp = mutableListOf<File>()
                for (subDir in subDirs) {
                    bottomUp.addAll(getSubdirectoriesBottomUp(subDir))
                    bottomUp.add(subDir)
                }
                for (subDir in bottomUp) {
                    actions.add(
                        UntangleAction(
                            ActionType.DELETE_EMPTY_FOLDER,
                            subDir.absolutePath,
                            "",
                            d.name,
                            "Delete empty subfolder: ${subDir.name}"
                        )
                    )
                    try {
                        if (subDir.delete()) {
                            log("  🗑 Deleted empty subfolder '${subDir.name}'")
                            c.flattened++
                        } else {
                            log("  ⚠ Could not delete subfolder '${subDir.name}'")
                        }
                    } catch (e: Exception) {
                        log("  ⚠ Error deleting subfolder '${subDir.name}': ${e.localizedMessage}")
                    }
                }
            }
        }

        val liveRemaining: List<File>? = if (isDryRun) null else {
            (d.listFiles() ?: emptyArray()).filter { !isHidden(it) }
        }
        val fileCount = liveRemaining?.count { it.isFile } ?: previewFileCount
        val otherCount = liveRemaining?.count { !it.isFile } ?: previewOtherCount

        if (fileCount == 1 && otherCount == 0) {
            val singleItem: File? = liveRemaining?.first { it.isFile }
            val singleName = singleItem?.name ?: previewSingleName ?: return

            if (isDryRun) {
                val landed = reserveUniqueName(rootTaken, singleName)
                actions.add(
                    UntangleAction(
                        ActionType.PROMOTE_SINGLE_FILE,
                        File(d, singleName).absolutePath,
                        File(rootDir, landed).absolutePath,
                        d.name,
                        "Move single file '$singleName' up to root folder '${rootDir.name}/'"
                    )
                )
                log("  ⏩ [Preview] Would move single file '$singleName' up to root directory")
                c.promoted++
                if (hasHidden) {
                    log("  ⏩ [Preview] Would keep '${d.name}' (contains hidden items)")
                } else {
                    actions.add(
                        UntangleAction(
                            ActionType.DELETE_EMPTY_FOLDER,
                            d.absolutePath,
                            "",
                            d.name,
                            "Delete empty container directory: ${d.name}"
                        )
                    )
                    log("  ⏩ [Preview] Would delete redundant parent container '${d.name}'")
                    c.deleted++
                }
                return
            }

            val item = singleItem ?: return
            try {
                if (!item.canRead() || !rootDir.canWrite()) {
                    log("  ❌ Failed to move file '${item.name}': Access denied")
                    return
                }
                val uniqueDest = findUniqueFile(rootDir, item.name)
                actions.add(
                    UntangleAction(
                        ActionType.PROMOTE_SINGLE_FILE,
                        item.absolutePath,
                        uniqueDest.absolutePath,
                        d.name,
                        "Move single file '${item.name}' up to root folder '${rootDir.name}/'"
                    )
                )
                if (item.renameTo(uniqueDest)) {
                    log("  ✨ Successfully moved single file: ${item.name} up to root directory")
                    c.promoted++
                    actions.add(
                        UntangleAction(
                            ActionType.DELETE_EMPTY_FOLDER,
                            d.absolutePath,
                            "",
                            d.name,
                            "Delete empty container directory: ${d.name}"
                        )
                    )
                    try {
                        if (d.delete()) {
                            log("  🗑 Deleted empty parent container '${d.name}'")
                            c.deleted++
                        } else {
                            log("  ⚠ Could not delete empty parent container '${d.name}'")
                        }
                    } catch (ex: Exception) {
                        log("  ⚠ Error deleting parent container '${d.name}': ${ex.localizedMessage}")
                    }
                } else {
                    log("  ❌ Failed to promote file '${item.name}'")
                }
            } catch (e: Exception) {
                log("  ❌ Error promoting file '${item.name}': ${e.localizedMessage}")
            }
        } else if (fileCount == 0 && otherCount == 0) {
            actions.add(
                UntangleAction(
                    ActionType.DELETE_EMPTY_FOLDER,
                    d.absolutePath,
                    "",
                    d.name,
                    "Delete redundant empty folder: ${d.name}"
                )
            )
            if (isDryRun) {
                if (hasHidden) {
                    log("  ⏩ [Preview] Would keep '${d.name}' (contains hidden items)")
                } else {
                    log("  ⏩ [Preview] Would delete redundant empty folder '${d.name}'")
                    c.deleted++
                }
            } else {
                try {
                    if (d.delete()) {
                        log("  🗑 Deleted empty folder '${d.name}'")
                        c.deleted++
                    } else {
                        log("  ⚠ Could not delete empty folder '${d.name}'")
                    }
                } catch (e: Exception) {
                    log("  ⚠ Error deleting folder '${d.name}': ${e.localizedMessage}")
                }
            }
        }
    }
}
