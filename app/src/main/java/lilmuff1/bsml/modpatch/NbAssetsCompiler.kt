package lilmuff1.bsml.modpatch

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import android.util.Log
import java.util.zip.ZipFile
import lilmuff1.bsml.state.PreparedModFile
import lilmuff1.bsml.state.VpnLogRepository
import org.json.JSONArray
import org.json.JSONObject

class NbAssetsCompiler(
    private val context: Context,
    private val enabledFeatureIds: Set<String> = emptySet(),
    private val onStage: (stage: String, done: Int, total: Int) -> Unit = { _, _, _ -> }
) {
    companion object {
        private const val LAST_MERGED_PATCH_JSON_FILE = "last_nbassets_patch.json"
        private const val STATIC_ASSET_INDEX_FILE = ".bsml_static_assets.json"

        @Volatile
        private var lastMergedPatchJson: String? = null

        fun lastMergedPatchJsonForTest(): String? = lastMergedPatchJson

        fun lastMergedPatchJsonFile(context: Context): File {
            return File(context.filesDir, LAST_MERGED_PATCH_JSON_FILE)
        }
    }

    fun compile(archive: File, outputDir: File, clearOutput: Boolean = true): List<PreparedModFile> {
        if (archive.isDirectory) {
            return compile(archive, outputDir, clearOutput, zip = null)
        }
        ZipFile(archive).use { zip ->
            return compile(archive, outputDir, clearOutput, zip)
        }
    }

    private fun compile(
        archive: File,
        outputDir: File,
        clearOutput: Boolean,
        zip: ZipFile?
    ): List<PreparedModFile> {
        val startedAt = System.nanoTime()
        onStage(lilmuff1.bsml.state.ModFilesRepository.STAGE_ARCHIVE, 0, 0)
        VpnLogRepository.log("NBASSETS prepare start file=${archive.name} clearOutput=$clearOutput")
        if (clearOutput && outputDir.exists()) outputDir.deleteRecursively()
        outputDir.mkdirs()

        val contentJson = JSONObject(readArchiveBytes(archive, ROOT_CONTENT_JSON, zip).decodeToString())
        val provider = OriginalAssetProvider(context, outputDir)
        val contentParts = buildContentParts(contentJson)
        val activePatchFiles = contentParts.flatMap { patchFilePaths(it.json) }.toSet()
        val allPatchFiles = collectAllPatchFilePaths(contentJson)
        val activeRoots = contentParts.map { it.root }.toSet()
        val inactiveFeatureRoots = collectAllFeatureRoots(contentJson) - activeRoots
        val patchJson = JSONObject()
        val roots = LinkedHashSet<String>()
        val prepared = LinkedHashMap<String, PreparedModFile>()
        val staticAssetCache = loadStaticAssetCache(archive)
        var staticCacheChanged = false
        var assetCount = 0
        var cachedAssetCount = 0
        var csvCount = 0

        contentParts.forEach { part ->
            roots += part.root
            val partPatchFiles = patchFilePaths(part.json)
            if (partPatchFiles.isEmpty()) {
                mergeTables(patchJson, part.json)
            } else {
                partPatchFiles.forEach { patchPath ->
                    val patch = JSONObject(readArchiveBytes(archive, patchPath, zip).decodeToString())
                    mergeTables(patchJson, patch)
                }
            }
        }

        val archiveFiles = listArchiveFiles(archive, zip)
        var scannedFiles = 0
        // Several parts can ship the same game file (base root + feature roots). The part that
        // comes later in contentParts (higher @priority) wins, not whichever entry zip lists last.
        val assetRanks = HashMap<String, Int>()
        archiveFiles.forEach { path ->
            scannedFiles++
            onStage(lilmuff1.bsml.state.ModFilesRepository.STAGE_ARCHIVE, scannedFiles, archiveFiles.size)
            val assetPath = archiveAssetPath(path, roots.toList(), allPatchFiles, inactiveFeatureRoots) ?: return@forEach
            // UI TOML: game keeps an existing config unless the new one has a higher version.
            // Empty or id-less files are skipped (the game ignores them anyway).
            val uiBytes = if (assetPath.startsWith("toml/") && assetPath.endsWith(".ui")) {
                tomlWithOverrideVersion(readArchiveBytes(archive, path, zip)) ?: return@forEach
            } else {
                null
            }
            val rank = archiveAssetRank(path, roots.toList())
            if ((assetRanks[assetPath] ?: Int.MIN_VALUE) > rank) return@forEach
            assetRanks[assetPath] = rank
            prepared[assetPath] = if (archive.isDirectory && uiBytes == null) {
                val sourceFile = File(archive, path)
                val cached = staticAssetCache.optJSONObject(path)
                val cachedSize = cached?.optLong("size", -1L) ?: -1L
                val cachedLastModified = cached?.optLong("lastModified", -1L) ?: -1L
                val cachedSha = cached?.optString("sha", "")?.takeIf { it.isNotBlank() }
                val sha = if (
                    cachedSha != null &&
                    cachedSize == sourceFile.length() &&
                    cachedLastModified == sourceFile.lastModified()
                ) {
                    cachedAssetCount++
                    cachedSha
                } else {
                    sha1Hex(sourceFile.inputStream()).also { newSha ->
                        staticAssetCache.put(
                            path,
                            JSONObject()
                                .put("assetPath", assetPath)
                                .put("sha", newSha)
                                .put("size", sourceFile.length())
                                .put("lastModified", sourceFile.lastModified())
                        )
                        staticCacheChanged = true
                    }
                }
                PreparedModFile(
                    path = assetPath,
                    sha = sha,
                    uri = Uri.fromFile(sourceFile).toString(),
                    size = sourceFile.length(),
                    lastModified = sourceFile.lastModified()
                )
            } else {
                val output = File(outputDir, assetPath)
                output.parentFile?.mkdirs()
                val bytes = uiBytes ?: readArchiveBytes(archive, path, zip)
                output.writeBytes(bytes)
                PreparedModFile(
                    path = assetPath,
                    sha = sha1Hex(bytes),
                    uri = Uri.fromFile(output).toString(),
                    size = output.length(),
                    lastModified = output.lastModified()
                )
            }
            assetCount++
        }
        if (staticCacheChanged) {
            saveStaticAssetCache(archive, staticAssetCache)
        }
        val currentPatchJson = patchJson.toString()
        val mergedPatchJson = if (clearOutput) {
            currentPatchJson
        } else {
            mergePatchJsonStrings(lastMergedPatchJsonFile(context).takeIf { it.isFile }?.readText(), currentPatchJson)
        }
        lastMergedPatchJson = mergedPatchJson
        lastMergedPatchJsonFile(context).writeText(mergedPatchJson)
        VpnLogRepository.log("NBASSETS prepare assets=$assetCount cached=$cachedAssetCount patches=${activePatchFiles.size} parts=${contentParts.size} file=${archive.name}")
        val tablePatches = patchJson.keysList()
            .sorted()
            .mapNotNull { tableName -> patchJson.optJSONObject(tableName)?.let { tableName to it } }
        tablePatches
            .forEachIndexed { tableIndex, (tableName, patch) ->
                onStage(lilmuff1.bsml.state.ModFilesRepository.STAGE_CSV, tableIndex, tablePatches.size)
                val tableStartedAt = System.nanoTime()
                runCatching {
                    val original = provider.resolveCsv(tableName)
                    val table = CsvTable.load(original.bytes)
                    val resolvedPatch = CsvPatchApplier.resolveWildcards(patch, table)
                    CsvPatchApplier.apply(table, resolvedPatch)
                    val output = File(outputDir, original.path)
                    output.parentFile?.mkdirs()
                    output.writeBytes(table.toCsvBytes())
                    prepared[original.path] = PreparedModFile(
                        path = original.path,
                        sha = sha1Hex(output.readBytes()),
                        uri = Uri.fromFile(output).toString(),
                        size = output.length(),
                        lastModified = output.lastModified()
                    )
                    csvCount++
                    onStage(lilmuff1.bsml.state.ModFilesRepository.STAGE_CSV, tableIndex + 1, tablePatches.size)
                    VpnLogRepository.log("NBASSETS csv table=$tableName path=${original.path} ms=${elapsedMs(tableStartedAt)}")
                }.getOrElse { error ->
                    VpnLogRepository.log(
                        "NBASSETS prepare csv failed table=$tableName error=${error::class.java.simpleName}: ${error.message ?: "unknown"}"
                    )
                    VpnLogRepository.log("NBASSETS prepare stack ${Log.getStackTraceString(error)}")
                    throw error
                }
            }

        val result = prepared.values.sortedBy { it.path }
        VpnLogRepository.log("NBASSETS prepare done files=${result.size} csv=$csvCount assets=$assetCount ms=${elapsedMs(startedAt)}")
        return result
    }

    private fun archiveAssetPath(
        path: String,
        roots: List<String>,
        patchFiles: Set<String>,
        inactiveFeatureRoots: Set<String>
    ): String? {
        if (path.startsWith("META-INF/") || path.startsWith("build/")) return null
        if (path == "metadata.json" || path == "feature_selection.json" || path == "mod_state.json") return null
        if (path == STATIC_ASSET_INDEX_FILE) return null
        if (patchFiles.contains(path)) return null
        if (inactiveFeatureRoots.any { root -> path == root || path.startsWith("$root/") }) return null

        val orderedRoots = roots
            .filter { it.isNotEmpty() }
            .sortedByDescending { it.length } +
            roots.filter { it.isEmpty() }
        val relative = orderedRoots.asSequence()
            .mapNotNull { root ->
                if (root.isEmpty()) {
                    path
                } else {
                    val prefix = "$root/"
                    if (path.startsWith(prefix)) path.removePrefix(prefix) else null
                }
            }
            .firstOrNull()
            ?: return null

        if (relative == ROOT_CONTENT_JSON) return null
        if (relative.endsWith(".csv")) return null
        val relativeFromToml = relative.fromTomlDirectory()
        if (relativeFromToml != null) return relativeFromToml.withTomlFileSubfolder().toFingerprintPath()
        if (relative.startsWith("icon") && relative.endsWith(".png") && relative == relative.substringAfterLast('/')) return null
        return relative.ifEmpty { null }?.toFingerprintPath()
    }

    /** Index of the root that owns [path]; higher means the part comes later and wins. */
    private fun archiveAssetRank(path: String, roots: List<String>): Int {
        roots.withIndex()
            .filter { it.value.isNotEmpty() }
            .sortedByDescending { it.value.length }
            .forEach { (index, root) ->
                if (path.startsWith("$root/")) return index
            }
        return roots.indexOf("").coerceAtLeast(0)
    }

    /**
     * UI TOML files live in a `toml/` folder, which may sit at any depth inside the
     * archive (e.g. "pack/toml/card.ui"). The game expects the path to start at that
     * folder, so everything above it is dropped. Returns null if there is no such folder.
     */
    private fun String.fromTomlDirectory(): String? {
        if (startsWith("toml/")) return this
        val index = indexOf("/toml/")
        return if (index >= 0) substring(index + 1) else null
    }

    /**
     * toml/<group>/x.ui becomes toml/<group>/x/x.ui, so each UI file gets its own folder.
     * A flat toml/x.ui has no group folder and stays as it is. Deeper paths are left alone.
     */
    private fun String.withTomlFileSubfolder(): String {
        val parts = split("/")
        if (parts.size != 3 || parts[0] != "toml" || !parts[2].endsWith(".ui")) return this
        val stem = parts[2].removeSuffix(".ui")
        return "toml/${parts[1]}/$stem/${parts[2]}"
    }

    private fun normalizePath(path: String): String {
        return path.replace('\\', '/').trimStart('/')
    }

    private fun listArchiveFiles(source: File, zip: ZipFile?): List<String> {
        if (source.isDirectory) {
            return source.walkTopDown()
                .filter { it.isFile }
                .map { it.relativeTo(source).invariantSeparatorsPath }
                .toList()
        }
        val archive = zip ?: ZipFile(source)
        return try {
            archive.entries().asSequence()
                .filterNot { it.isDirectory }
                .map { it.name }
                .toList()
        } finally {
            if (zip == null) archive.close()
        }
    }

    private fun readArchiveBytes(source: File, path: String, zip: ZipFile?): ByteArray {
        if (source.isDirectory) {
            return File(source, path).readBytes()
        }
        val archive = zip ?: ZipFile(source)
        return try {
            val entry = archive.getEntry(path) ?: error("file not found: $path")
            archive.getInputStream(entry).use { it.readBytes() }
        } finally {
            if (zip == null) archive.close()
        }
    }

    private fun loadStaticAssetCache(source: File): JSONObject {
        if (!source.isDirectory) return JSONObject()
        val file = File(source, STATIC_ASSET_INDEX_FILE)
        if (!file.isFile) return JSONObject()
        return runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
    }

    private fun saveStaticAssetCache(source: File, cache: JSONObject) {
        if (!source.isDirectory) return
        runCatching {
            File(source, STATIC_ASSET_INDEX_FILE).writeText(cache.toString())
        }
    }

    private fun String.toFingerprintPath(): String {
        return replace(" ", "")
    }

    private fun sha1Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(bytes)
        return digest.joinToString(separator = "") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun sha1Hex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-1")
        val buffer = ByteArray(256 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString(separator = "") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun JSONObject.keysList(): List<String> {
        val result = ArrayList<String>()
        val iterator = keys()
        while (iterator.hasNext()) {
            result += iterator.next()
        }
        return result
    }

    private fun patchFilePaths(contentJson: JSONObject): List<String> {
        val value = contentJson.opt("@patches") ?: return emptyList()
        return when (value) {
            is JSONArray -> buildList {
                for (index in 0 until value.length()) {
                    value.optString(index, "").normalizeArchivePathOrNull()?.let(::add)
                }
            }
            is String -> listOfNotNull(value.normalizeArchivePathOrNull())
            else -> emptyList()
        }
    }

    private fun collectAllPatchFilePaths(contentJson: JSONObject): Set<String> {
        val result = LinkedHashSet<String>()
        result += patchFilePaths(contentJson)
        val features = contentJson.optJSONObject("@features") ?: return result
        features.keysList().forEach { key ->
            features.optJSONObject(key)?.let { featureJson ->
                result += patchFilePaths(featureJson)
            }
        }
        return result
    }

    private fun collectAllFeatureRoots(contentJson: JSONObject): Set<String> {
        val features = contentJson.optJSONObject("@features") ?: return emptySet()
        return features.keysList()
            .mapNotNull { key ->
                features.optJSONObject(key)
                    ?.takeIf { it.has("@root") }
                    ?.optString("@root", "")
                    ?.normalizeRoot()
                    ?.takeIf { it.isNotEmpty() }
            }
            .toSet()
    }

    private fun String.normalizeArchivePathOrNull(): String? {
        return replace('\\', '/').trimStart('/').takeIf { it.isNotBlank() }
    }

    private fun buildContentParts(contentJson: JSONObject): List<ContentPart> {
        val result = ArrayList<ContentPart>()
        result += ContentPart(
            json = contentJson,
            root = contentJson.optString("@root", "").normalizeRoot(),
            key = null
        )

        val features = contentJson.optJSONObject("@features") ?: return result
        features.keysList()
            .map { key -> key to features.getJSONObject(key) }
            .filter { (key, _) -> key in enabledFeatureIds }
            .sortedWith { left, right ->
                val priorityCompare = left.second.optInt("@priority", 0).compareTo(right.second.optInt("@priority", 0))
                if (priorityCompare != 0) priorityCompare else left.first.compareTo(right.first)
            }
            .forEach { (key, json) ->
                result += ContentPart(
                    json = json,
                    root = json.optString("@root", "").normalizeRoot(),
                    key = key
                )
            }
        return result
    }

    private fun String.normalizeRoot(): String {
        return replace('\\', '/').trim('/')
    }

    private fun mergeTables(base: JSONObject, updates: JSONObject) {
        updates.keysList()
            .filterNot(::isNbAssetsMetadataKey)
            .forEach { key ->
                val incoming = updates.get(key)
                val current = base.opt(key)
                if (current is JSONObject && incoming is JSONObject) {
                    mergeTables(current, incoming)
                } else {
                    base.put(key, incoming)
                }
            }
    }

    private fun mergePatchJsonStrings(baseJson: String?, updateJson: String): String {
        val base = baseJson?.takeIf { it.isNotBlank() }?.let(::JSONObject) ?: JSONObject()
        mergeTables(base, JSONObject(updateJson))
        return base.toString()
    }
}

private data class ContentPart(
    val json: JSONObject,
    val root: String,
    val key: String?
)

private fun elapsedMs(startedAtNanos: Long): String {
    return "%.3f".format((System.nanoTime() - startedAtNanos) / 1_000_000.0)
}

/** Version written into every UI TOML so mods replace the game's built-in config with the same id. */
private const val UI_TOML_OVERRIDE_VERSION = 99999

/**
 * Returns the TOML bytes with a `version` key set high enough to override built-in configs,
 * or null if the file is empty or has no `id`.
 */
private fun tomlWithOverrideVersion(bytes: ByteArray): ByteArray? {
    if (bytes.isEmpty()) return null
    val text = bytes.decodeToString()
    if (!Regex("(?m)^\\s*id\\s*=\\s*\"[^\"]+\"").containsMatchIn(text)) return null
    val versionLine = "version = $UI_TOML_OVERRIDE_VERSION"
    val versionRegex = Regex("(?m)^\\s*version\\s*=.*$")
    val updated = if (versionRegex.containsMatchIn(text)) {
        versionRegex.replace(text, versionLine)
    } else {
        "$versionLine\n$text"
    }
    return updated.toByteArray()
}
