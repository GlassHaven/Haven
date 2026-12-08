package sh.haven.core.local.proot

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

/** Thrown when an OCI / Docker image reference string is syntactically invalid (#863). */
class OciReferenceException(message: String) : IllegalArgumentException(message)

/** Thrown when an OCI / Docker registry request, auth exchange, or digest check fails (#863). */
class OciRegistryException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Parsed OCI / Docker image reference (#863).
 *
 * Normalizes Docker Hub shorthands (`ubuntu:24.04` -> `registry-1.docker.io/library/ubuntu:24.04`,
 * `bitnami/minideb:bookworm` -> `registry-1.docker.io/bitnami/minideb:bookworm`) as well as
 * explicit registries (`ghcr.io/owner/tool:v1`, `quay.io/org/img@sha256:...`, `localhost:5000/app:dev`).
 */
data class OciImageRef(
    val rawReference: String,
    val scheme: String,
    val registry: String,
    val repository: String,
    val tag: String?,
    val digest: String?,
) {
    val displayRegistry: String
        get() = if (registry == DOCKER_HUB_REGISTRY) "docker.io" else registry

    val manifestReference: String
        get() = digest ?: tag ?: "latest"

    fun canonicalDisplay(): String {
        val repoDisplay = if (registry == DOCKER_HUB_REGISTRY && repository.startsWith("library/")) {
            repository.removePrefix("library/")
        } else if (registry == DOCKER_HUB_REGISTRY) {
            repository
        } else {
            "$registry/$repository"
        }
        return buildString {
            append(repoDisplay)
            if (!tag.isNullOrEmpty()) {
                append(':').append(tag)
            }
            if (!digest.isNullOrEmpty()) {
                append('@').append(digest)
            }
        }
    }

    /** Suggest a valid Haven distro slug (`[a-z0-9][a-z0-9._-]*`) derived from the image name and tag. */
    fun suggestedDistroSlug(): String {
        val leaf = repository.substringAfterLast('/').lowercase(Locale.ROOT)
        val versionPart = when {
            !tag.isNullOrEmpty() -> tag.lowercase(Locale.ROOT)
            !digest.isNullOrEmpty() -> digest.substringAfter("sha256:").take(8)
            else -> "latest"
        }
        val cleaned = "oci-$leaf-$versionPart"
            .replace(Regex("[^a-z0-9._-]+"), "-")
            .trim('-', '.', '_')
        return if (cleaned.isEmpty() || cleaned[0] !in 'a'..'z' && cleaned[0] !in '0'..'9') {
            "oci-image"
        } else {
            cleaned.take(64)
        }
    }

    /** Human-readable label for the distro picker. */
    fun suggestedLabel(): String = canonicalDisplay()

    companion object {
        const val DOCKER_HUB_REGISTRY = "registry-1.docker.io"

        private val REPO_REGEX = Regex("^[a-z0-9]+(?:[._/-][a-z0-9]+)*$")
        private val TAG_REGEX = Regex("^[A-Za-z0-9_][A-Za-z0-9._-]{0,127}$")
        private val SHA256_DIGEST_REGEX = Regex("^sha256:[0-9a-f]{64}$")

        fun parse(raw: String): OciImageRef {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                throw OciReferenceException("Image reference cannot be empty (for example: ubuntu:24.04).")
            }

            var explicitScheme: String? = null
            val withoutScheme = when {
                trimmed.startsWith("docker://", ignoreCase = true) -> trimmed.substring(9)
                trimmed.startsWith("oci://", ignoreCase = true) -> trimmed.substring(6)
                trimmed.startsWith("https://", ignoreCase = true) -> {
                    explicitScheme = "https"
                    trimmed.substring(8)
                }
                trimmed.startsWith("http://", ignoreCase = true) -> {
                    explicitScheme = "http"
                    trimmed.substring(7)
                }
                trimmed.contains("://") -> throw OciReferenceException(
                    "Unsupported scheme in '$trimmed'. Use an image reference like ubuntu:24.04 or ghcr.io/owner/image:tag.",
                )
                else -> trimmed
            }.trim().trimEnd('/')

            if (withoutScheme.isEmpty() || withoutScheme.any { it.isWhitespace() }) {
                throw OciReferenceException("Invalid image reference '$trimmed'.")
            }

            // Split optional @sha256:<hex> digest suffix first.
            val atIdx = withoutScheme.indexOf('@')
            val digestPart: String?
            val beforeDigest: String
            if (atIdx >= 0) {
                beforeDigest = withoutScheme.substring(0, atIdx)
                digestPart = withoutScheme.substring(atIdx + 1).lowercase(Locale.ROOT)
                if (!SHA256_DIGEST_REGEX.matches(digestPart)) {
                    throw OciReferenceException(
                        "Invalid image digest '@$digestPart': expected @sha256:<64 hex chars>.",
                    )
                }
            } else {
                beforeDigest = withoutScheme
                digestPart = null
            }

            if (beforeDigest.isEmpty()) {
                throw OciReferenceException("Missing repository name in '$trimmed'.")
            }

            // Split registry vs repository path. Per Docker reference grammar, the first
            // path segment is a registry host only when there is a '/' AND that segment
            // contains '.' or ':' or equals "localhost".
            val firstSlash = beforeDigest.indexOf('/')
            val rawRegistry: String?
            val repoAndTag: String
            if (firstSlash < 0) {
                rawRegistry = null
                repoAndTag = beforeDigest
            } else {
                val firstSeg = beforeDigest.substring(0, firstSlash)
                if (firstSeg.contains('.') || firstSeg.contains(':') || firstSeg.equals("localhost", ignoreCase = true)) {
                    rawRegistry = firstSeg
                    repoAndTag = beforeDigest.substring(firstSlash + 1)
                } else {
                    rawRegistry = null
                    repoAndTag = beforeDigest
                }
            }

            if (repoAndTag.isEmpty()) {
                throw OciReferenceException("Missing repository path in '$trimmed'.")
            }

            // A ':' after the last '/' separates the tag (never confused with a registry port,
            // which was already peeled off into rawRegistry).
            val lastSlash = repoAndTag.lastIndexOf('/')
            val colonAfterSlash = repoAndTag.indexOf(':', startIndex = if (lastSlash >= 0) lastSlash + 1 else 0)
            val rawRepo: String
            val tagPart: String?
            if (colonAfterSlash >= 0) {
                rawRepo = repoAndTag.substring(0, colonAfterSlash)
                tagPart = repoAndTag.substring(colonAfterSlash + 1)
                if (!TAG_REGEX.matches(tagPart)) {
                    throw OciReferenceException("Invalid image tag ':$tagPart' in '$trimmed'.")
                }
            } else {
                rawRepo = repoAndTag
                tagPart = if (digestPart == null) "latest" else null
            }

            val normalizedRegistry = when (val host = rawRegistry?.lowercase(Locale.ROOT)) {
                null, "docker.io", "index.docker.io", DOCKER_HUB_REGISTRY -> DOCKER_HUB_REGISTRY
                else -> {
                    if (!isValidRegistryHostPort(host)) {
                        throw OciReferenceException("Invalid registry host '$rawRegistry' in '$trimmed'.")
                    }
                    host
                }
            }

            val loweredRepo = rawRepo.lowercase(Locale.ROOT)
            if (loweredRepo != rawRepo) {
                throw OciReferenceException("OCI repository names must be lowercase: '$rawRepo'.")
            }
            val normalizedRepo = if (normalizedRegistry == DOCKER_HUB_REGISTRY && !loweredRepo.contains('/')) {
                "library/$loweredRepo"
            } else {
                loweredRepo
            }
            if (!REPO_REGEX.matches(normalizedRepo) || normalizedRepo.contains("//")) {
                throw OciReferenceException("Invalid repository path '$rawRepo' in '$trimmed'.")
            }

            val resolvedScheme = explicitScheme ?: if (isLoopbackHost(normalizedRegistry)) "http" else "https"
            return OciImageRef(
                rawReference = trimmed,
                scheme = resolvedScheme,
                registry = normalizedRegistry,
                repository = normalizedRepo,
                tag = tagPart,
                digest = digestPart,
            )
        }

        private fun isLoopbackHost(hostPort: String): Boolean {
            val host = hostPort.substringBefore(':')
            return host == "localhost" || host == "127.0.0.1"
        }

        private fun isValidRegistryHostPort(hostPort: String): Boolean {
            if (hostPort.isEmpty()) return false
            val colon = hostPort.lastIndexOf(':')
            val host: String
            if (colon >= 0) {
                host = hostPort.substring(0, colon)
                val port = hostPort.substring(colon + 1).toIntOrNull() ?: return false
                if (port !in 1..65535) return false
            } else {
                host = hostPort
            }
            return host.matches(Regex("^[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?$"))
        }
    }
}

/** Parsed `WWW-Authenticate: Bearer ...` challenge from an OCI v2 registry (#863). */
internal data class BearerAuthChallenge(
    val realm: String,
    val service: String?,
    val scope: String?,
) {
    companion object {
        fun parse(headerValue: String): BearerAuthChallenge? {
            val trimmed = headerValue.trim()
            val bearerIdx = findBearerPrefix(trimmed) ?: return null
            val paramsStr = trimmed.substring(bearerIdx).trim()
            val params = LinkedHashMap<String, String>()
            var i = 0
            while (i < paramsStr.length) {
                while (i < paramsStr.length && (paramsStr[i].isWhitespace() || paramsStr[i] == ',')) i++
                if (i >= paramsStr.length) break
                val keyStart = i
                while (i < paramsStr.length && paramsStr[i] != '=' && paramsStr[i] != ',' && !paramsStr[i].isWhitespace()) {
                    i++
                }
                val key = paramsStr.substring(keyStart, i).lowercase(Locale.ROOT)
                while (i < paramsStr.length && paramsStr[i].isWhitespace()) i++
                if (i >= paramsStr.length || paramsStr[i] != '=') {
                    // Another auth scheme token without '=' terminates Bearer params.
                    break
                }
                i++ // '='
                while (i < paramsStr.length && paramsStr[i].isWhitespace()) i++
                if (i >= paramsStr.length) break
                val value = if (paramsStr[i] == '"') {
                    i++ // opening quote
                    val sb = StringBuilder()
                    while (i < paramsStr.length) {
                        val c = paramsStr[i++]
                        if (c == '"') break
                        if (c == '\\' && i < paramsStr.length) {
                            sb.append(paramsStr[i++])
                        } else {
                            sb.append(c)
                        }
                    }
                    sb.toString()
                } else {
                    val valStart = i
                    while (i < paramsStr.length && paramsStr[i] != ',' && !paramsStr[i].isWhitespace()) i++
                    paramsStr.substring(valStart, i)
                }
                if (key.isNotEmpty()) {
                    params[key] = value
                }
            }
            val realm = params["realm"]?.takeIf { it.isNotBlank() } ?: return null
            return BearerAuthChallenge(
                realm = realm,
                service = params["service"]?.takeIf { it.isNotEmpty() },
                scope = params["scope"]?.takeIf { it.isNotEmpty() },
            )
        }

        private fun findBearerPrefix(s: String): Int? {
            val match = Regex("(?i)(?:^|,\\s*)Bearer\\s+").find(s) ?: return null
            return match.range.last + 1
        }
    }
}

/** Layer blob descriptor resolved from an OCI v1 or Docker v2 image manifest (#863). */
data class OciLayerDescriptor(
    val digest: String,
    val size: Long,
    val mediaType: String,
    val format: RootfsFormat,
)

/**
 * Persisted OCI image runtime metadata stored in `<rootfsDir>/.haven-oci.json` (#863).
 *
 * Travels with the rootfs across `export_distro` / `import_distro` backups and seeds
 * `/etc/profile.d/haven-oci-env.sh` so toolchain images (`golang`, `rust`, `python`, `node`)
 * expose their configured `PATH` and runtime variables inside PRoot login shells.
 */
data class OciImageMetadata(
    val imageRef: String,
    val resolvedDigest: String,
    val architecture: String,
    val os: String = "linux",
    val variant: String? = null,
    val env: List<String> = emptyList(),
    val entrypoint: List<String> = emptyList(),
    val cmd: List<String> = emptyList(),
    val workingDir: String = "",
    val user: String = "",
    val layerCount: Int = 0,
    val exposedPorts: List<Int> = emptyList(),
) {
    fun toJson(): String {
        val sb = StringBuilder()
        JsonWriter(sb).obj {
            field("schemaVersion", 1)
            field("imageRef", imageRef)
            field("resolvedDigest", resolvedDigest)
            field("architecture", architecture)
            field("os", os)
            if (!variant.isNullOrEmpty()) field("variant", variant)
            field("layerCount", layerCount)
            if (workingDir.isNotEmpty()) field("workingDir", workingDir)
            if (user.isNotEmpty()) field("user", user)
            fieldArray("env") { env.forEach { element(it) } }
            fieldArray("entrypoint") { entrypoint.forEach { element(it) } }
            fieldArray("cmd") { cmd.forEach { element(it) } }
            if (exposedPorts.isNotEmpty()) {
                fieldArray("exposedPorts") { exposedPorts.distinct().sorted().forEach { element(it) } }
            }
        }
        sb.append('\n')
        return sb.toString()
    }

    /**
     * Render `/etc/profile.d/haven-oci-env.sh` for POSIX `/bin/sh` login shells.
     * Skips invalid variable names and protects `HOME` / `TERM` already set by Haven's PTY.
     */
    fun renderProfileEnvScript(): String {
        if (env.isEmpty() && workingDir.isEmpty()) return ""
        val validKey = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        val protectedKeys = setOf("HOME", "TERM", "USER", "LOGNAME", "SHELL")
        val sb = StringBuilder()
        sb.append("# Generated by Haven from OCI image config (").append(imageRef.replace('\n', ' ')).append(")\n")
        for (entry in env) {
            val eq = entry.indexOf('=')
            if (eq <= 0) continue
            val key = entry.substring(0, eq)
            val rawVal = entry.substring(eq + 1)
            if (!validKey.matches(key) || key in protectedKeys) continue
            val quoted = singleQuotePosix(rawVal)
            if (key == "PATH") {
                // Prepend image-specific PATH dirs (e.g. /usr/local/go/bin) while keeping standard dirs.
                sb.append("case \":\${PATH:-}:\" in\n")
                sb.append("  *:").append(quoted).append(":*) ;;\n")
                sb.append("  *) PATH=").append(quoted).append("\${PATH:+:\$PATH}; export PATH ;;\n")
                sb.append("esac\n")
            } else {
                sb.append("export ").append(key).append('=').append(quoted).append('\n')
            }
        }
        return sb.toString()
    }

    companion object {
        fun fromJson(rawJson: String): OciImageMetadata {
            val root = StrictJsonParser(rawJson, allowDuplicateKeys = true).parseDocument().asObject("ociMetadata")
            return OciImageMetadata(
                imageRef = root.reqString("imageRef", "ociMetadata"),
                resolvedDigest = root.reqString("resolvedDigest", "ociMetadata"),
                architecture = root.optNullableString("architecture", "ociMetadata").orEmpty().ifEmpty { "unknown" },
                os = root.optNullableString("os", "ociMetadata").orEmpty().ifEmpty { "linux" },
                variant = root.optNullableString("variant", "ociMetadata")?.takeIf { it.isNotEmpty() },
                env = root.optArray("env", "ociMetadata")?.map { it.asString("ociMetadata.env[]") }.orEmpty(),
                entrypoint = root.optArray("entrypoint", "ociMetadata")?.map { it.asString("ociMetadata.entrypoint[]") }.orEmpty(),
                cmd = root.optArray("cmd", "ociMetadata")?.map { it.asString("ociMetadata.cmd[]") }.orEmpty(),
                workingDir = root.optNullableString("workingDir", "ociMetadata").orEmpty(),
                user = root.optNullableString("user", "ociMetadata").orEmpty(),
                layerCount = (root.entries["layerCount"] as? JsonNum)?.toExactInt("ociMetadata.layerCount") ?: 0,
                exposedPorts = root.optArray("exposedPorts", "ociMetadata")
                    ?.mapNotNull { (it as? JsonNum)?.toExactInt("ociMetadata.exposedPorts[]")?.takeIf { p -> p in 1..65535 } }
                    .orEmpty(),
            )
        }

        private fun singleQuotePosix(value: String): String =
            "'" + value.replace("'", "'\\''") + "'"
    }
}

data class OciResolvedImage(
    val ref: OciImageRef,
    val manifestDigest: String,
    val metadata: OciImageMetadata,
    val layers: List<OciLayerDescriptor>,
)

data class OciPulledLayer(
    val descriptor: OciLayerDescriptor,
    val file: File,
)

/**
 * Daemonless OCI Distribution Spec v2 / Docker Registry HTTP API v2 client (#863).
 *
 * Resolves single-arch manifests and multi-arch manifest lists / OCI image indexes, performs
 * anonymous `WWW-Authenticate: Bearer` token exchange (Docker Hub, GHCR, Quay, ECR Public, etc.),
 * strips `Authorization` headers across cross-host CDN blob redirects (S3 / Cloudflare R2 / Azure),
 * and verifies SHA-256 digests on child manifests, config JSON, and every downloaded layer blob.
 */
class OciImageClient(
    private val connectTimeoutMs: Int = 20_000,
    private val readTimeoutMs: Int = 60_000,
) {
    fun resolveAndDownloadLayers(
        ref: OciImageRef,
        targetArch: Arch,
        cacheDir: File,
        allowForeignArchFallback: Boolean = true,
        onProgress: (Int) -> Unit = {},
    ): Pair<OciResolvedImage, List<OciPulledLayer>> {
        cacheDir.mkdirs()
        val tokenHolder = arrayOfNulls<String>(1)

        val resolved = resolveImage(
            ref = ref,
            targetArch = targetArch,
            allowForeignArchFallback = allowForeignArchFallback,
            tokenHolder = tokenHolder,
        )
        if (resolved.layers.isEmpty()) {
            throw OciRegistryException("Image '${ref.canonicalDisplay()}' contains 0 filesystem layers.")
        }

        val totalBytes = resolved.layers.sumOf { it.size.coerceAtLeast(0L) }
        var completedBytes = 0L
        onProgress(0)

        val pulled = ArrayList<OciPulledLayer>(resolved.layers.size)
        for ((index, layer) in resolved.layers.withIndex()) {
            val hex = requireSha256Hex(layer.digest, "layer[$index]")
            val ext = if (layer.format == RootfsFormat.TAR_GZ) "tar.gz" else "tar"
            val destFile = File(cacheDir, "oci-blob-$hex.$ext")

            if (destFile.isFile && sha256HexOfFile(destFile) == hex) {
                completedBytes += layer.size.coerceAtLeast(destFile.length())
                reportProgress(completedBytes, totalBytes, index + 1, resolved.layers.size, onProgress)
                pulled.add(OciPulledLayer(layer, destFile))
                continue
            }

            val partFile = File(cacheDir, "oci-blob-$hex.$ext.part")
            val blobUrl = "${ref.scheme}://${ref.registry}/v2/${ref.repository}/blobs/${layer.digest}"
            downloadToVerifiedFile(
                url = blobUrl,
                expectedSha256Hex = hex,
                partFile = partFile,
                destFile = destFile,
                ref = ref,
                tokenHolder = tokenHolder,
            ) { bytesInLayer ->
                reportProgress(
                    completedBytes + bytesInLayer,
                    totalBytes,
                    index,
                    resolved.layers.size,
                    onProgress,
                )
            }
            completedBytes += layer.size.coerceAtLeast(destFile.length())
            reportProgress(completedBytes, totalBytes, index + 1, resolved.layers.size, onProgress)
            pulled.add(OciPulledLayer(layer, destFile))
        }
        onProgress(100)
        return resolved to pulled
    }

    internal fun resolveImage(
        ref: OciImageRef,
        targetArch: Arch,
        allowForeignArchFallback: Boolean = true,
        tokenHolder: Array<String?> = arrayOfNulls(1),
    ): OciResolvedImage {
        val initialUrl = "${ref.scheme}://${ref.registry}/v2/${ref.repository}/manifests/${ref.manifestReference}"
        val initialBytes = fetchBytesWithAuth(
            url = initialUrl,
            accept = MANIFEST_ACCEPT_HEADER,
            ref = ref,
            tokenHolder = tokenHolder,
            maxBytes = MAX_MANIFEST_BYTES,
        )
        ref.digest?.let { pinned ->
            val expectedHex = requireSha256Hex(pinned, "image reference digest")
            val actualHex = sha256Hex(initialBytes)
            if (actualHex != expectedHex) {
                throw OciRegistryException(
                    "Manifest SHA-256 mismatch for '${ref.canonicalDisplay()}': expected $expectedHex, got $actualHex.",
                )
            }
        }

        val initialDoc = parseJsonObject(initialBytes, "manifest")
        val manifestBytes: ByteArray
        val manifestObj: JsonObj
        val manifestDigest: String
        val selectedVariant: String?

        val indexEntries = initialDoc.optArray("manifests", "manifest")
        if (indexEntries != null) {
            val chosen = selectPlatformManifest(
                entries = indexEntries,
                targetArch = targetArch,
                allowForeignArchFallback = allowForeignArchFallback,
                imageDisplay = ref.canonicalDisplay(),
            )
            selectedVariant = chosen.variant
            val childHex = requireSha256Hex(chosen.digest, "index manifest digest")
            val childUrl = "${ref.scheme}://${ref.registry}/v2/${ref.repository}/manifests/${chosen.digest}"
            manifestBytes = fetchBytesWithAuth(
                url = childUrl,
                accept = SINGLE_MANIFEST_ACCEPT_HEADER,
                ref = ref,
                tokenHolder = tokenHolder,
                maxBytes = MAX_MANIFEST_BYTES,
            )
            val actualChildHex = sha256Hex(manifestBytes)
            if (actualChildHex != childHex) {
                throw OciRegistryException(
                    "Child manifest SHA-256 mismatch for '${ref.canonicalDisplay()}': expected $childHex, got $actualChildHex.",
                )
            }
            manifestObj = parseJsonObject(manifestBytes, "childManifest")
            manifestDigest = "sha256:$actualChildHex"
        } else {
            manifestBytes = initialBytes
            manifestObj = initialDoc
            manifestDigest = "sha256:${sha256Hex(manifestBytes)}"
            selectedVariant = null
        }

        val configObj = manifestObj.reqObject("config", "manifest")
        val configDigest = configObj.reqString("digest", "manifest.config")
        val configHex = requireSha256Hex(configDigest, "manifest.config.digest")

        val rawLayers = manifestObj.reqArray("layers", "manifest")
        val layers = rawLayers.mapIndexed { idx, item ->
            val layerObj = item.asObject("manifest.layers[$idx]")
            val mediaType = layerObj.optNullableString("mediaType", "manifest.layers[$idx]").orEmpty()
            val digest = layerObj.reqString("digest", "manifest.layers[$idx]")
            requireSha256Hex(digest, "manifest.layers[$idx].digest")
            val size = layerObj.optLong("size", "manifest.layers[$idx]") ?: 0L
            val format = layerFormatForMediaType(mediaType)
            OciLayerDescriptor(
                digest = digest,
                size = size,
                mediaType = mediaType,
                format = format,
            )
        }

        val configUrl = "${ref.scheme}://${ref.registry}/v2/${ref.repository}/blobs/$configDigest"
        val configBytes = fetchBytesWithAuth(
            url = configUrl,
            accept = CONFIG_ACCEPT_HEADER,
            ref = ref,
            tokenHolder = tokenHolder,
            maxBytes = MAX_CONFIG_BYTES,
        )
        val actualConfigHex = sha256Hex(configBytes)
        if (actualConfigHex != configHex) {
            throw OciRegistryException(
                "Config blob SHA-256 mismatch for '${ref.canonicalDisplay()}': expected $configHex, got $actualConfigHex.",
            )
        }
        val parsedConfig = parseJsonObject(configBytes, "imageConfig")
        val runtimeCfg = parsedConfig.optObject("config", "imageConfig")
            ?: parsedConfig.optObject("container_config", "imageConfig")

        val metadata = OciImageMetadata(
            imageRef = ref.canonicalDisplay(),
            resolvedDigest = manifestDigest,
            architecture = parsedConfig.optNullableString("architecture", "imageConfig")
                .orEmpty()
                .ifEmpty { ociArchFor(targetArch) },
            os = parsedConfig.optNullableString("os", "imageConfig").orEmpty().ifEmpty { "linux" },
            variant = parsedConfig.optNullableString("variant", "imageConfig")?.takeIf { it.isNotEmpty() }
                ?: selectedVariant,
            env = runtimeCfg?.optArray("Env", "imageConfig.config")?.map { it.asString("Env[]") }.orEmpty(),
            entrypoint = runtimeCfg?.optArray("Entrypoint", "imageConfig.config")?.map { it.asString("Entrypoint[]") }.orEmpty(),
            cmd = runtimeCfg?.optArray("Cmd", "imageConfig.config")?.map { it.asString("Cmd[]") }.orEmpty(),
            workingDir = runtimeCfg?.optNullableString("WorkingDir", "imageConfig.config").orEmpty(),
            user = runtimeCfg?.optNullableString("User", "imageConfig.config").orEmpty(),
            layerCount = layers.size,
            exposedPorts = runtimeCfg?.optObject("ExposedPorts", "imageConfig.config")
                ?.entries?.keys
                ?.mapNotNull { raw -> raw.substringBefore('/').trim().toIntOrNull()?.takeIf { it in 1..65535 } }
                ?.distinct()
                ?.sorted()
                .orEmpty(),
        )

        return OciResolvedImage(
            ref = ref,
            manifestDigest = manifestDigest,
            metadata = metadata,
            layers = layers,
        )
    }

    private data class IndexCandidate(
        val digest: String,
        val architecture: String,
        val os: String,
        val variant: String?,
    )

    private fun selectPlatformManifest(
        entries: List<JsonVal>,
        targetArch: Arch,
        allowForeignArchFallback: Boolean,
        imageDisplay: String,
    ): IndexCandidate {
        val linuxCandidates = ArrayList<IndexCandidate>()
        for ((idx, item) in entries.withIndex()) {
            val obj = item.asObject("manifests[$idx]")
            val annotations = obj.optObject("annotations", "manifests[$idx]")
            val refType = annotations?.optNullableString("vnd.docker.reference.type", "annotations")
            if (refType == "attestation-manifest") continue

            val platform = obj.optObject("platform", "manifests[$idx]") ?: continue
            val os = platform.optNullableString("os", "platform").orEmpty().lowercase(Locale.ROOT)
            val arch = platform.optNullableString("architecture", "platform").orEmpty().lowercase(Locale.ROOT)
            val variant = platform.optNullableString("variant", "platform")?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            if (os != "linux" || arch.isEmpty() || arch == "unknown") continue
            val digest = obj.reqString("digest", "manifests[$idx]")
            linuxCandidates.add(IndexCandidate(digest = digest, architecture = arch, os = os, variant = variant))
        }

        if (linuxCandidates.isEmpty()) {
            throw OciRegistryException("No Linux platform manifest found in image '$imageDisplay'.")
        }

        val wantedArch = ociArchFor(targetArch)
        val exactArchMatches = linuxCandidates.filter { it.architecture == wantedArch }
        if (exactArchMatches.isNotEmpty()) {
            return when (targetArch) {
                Arch.AARCH64 -> exactArchMatches.firstOrNull { it.variant == "v8" || it.variant == null }
                    ?: exactArchMatches.first()
                Arch.ARM -> exactArchMatches.firstOrNull { it.variant == "v7" }
                    ?: exactArchMatches.firstOrNull { it.variant == null || it.variant == "v6" }
                    ?: exactArchMatches.first()
                Arch.X86_64 -> exactArchMatches.first()
            }
        }

        if (allowForeignArchFallback) {
            // Prefer amd64 or arm64 so Haven's bundled qemu-user can emulate it (#325).
            linuxCandidates.firstOrNull { it.architecture == "amd64" }?.let { return it }
            linuxCandidates.firstOrNull { it.architecture == "arm64" }?.let { return it }
            return linuxCandidates.first()
        }

        val available = linuxCandidates.joinToString(", ") { c ->
            if (c.variant != null) "${c.os}/${c.architecture}/${c.variant}" else "${c.os}/${c.architecture}"
        }
        throw OciRegistryException(
            "Image '$imageDisplay' has no linux/$wantedArch manifest (available: $available).",
        )
    }

    private fun fetchBytesWithAuth(
        url: String,
        accept: String,
        ref: OciImageRef,
        tokenHolder: Array<String?>,
        maxBytes: Int,
    ): ByteArray {
        return openStreamWithAuthAndRedirects(
            initialUrl = url,
            accept = accept,
            ref = ref,
            tokenHolder = tokenHolder,
        ) { stream ->
            readBoundedBytes(stream, maxBytes)
        }
    }

    private fun downloadToVerifiedFile(
        url: String,
        expectedSha256Hex: String,
        partFile: File,
        destFile: File,
        ref: OciImageRef,
        tokenHolder: Array<String?>,
        onBytes: (Long) -> Unit,
    ) {
        partFile.parentFile?.mkdirs()
        openStreamWithAuthAndRedirects(
            initialUrl = url,
            accept = "*/*",
            ref = ref,
            tokenHolder = tokenHolder,
        ) { stream ->
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            FileOutputStream(partFile).use { fos ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    digest.update(buf, 0, n)
                    fos.write(buf, 0, n)
                    written += n
                    onBytes(written)
                }
            }
            val actualHex = digest.digest().toHexLower()
            if (actualHex != expectedSha256Hex) {
                partFile.delete()
                throw OciRegistryException(
                    "Layer blob SHA-256 mismatch for '${ref.canonicalDisplay()}': expected $expectedSha256Hex, got $actualHex.",
                )
            }
            if (destFile.exists() && !destFile.delete()) {
                partFile.delete()
                throw OciRegistryException("Could not replace existing cached blob ${destFile.name}.")
            }
            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }
        }
    }

    private fun <T> openStreamWithAuthAndRedirects(
        initialUrl: String,
        accept: String,
        ref: OciImageRef,
        tokenHolder: Array<String?>,
        reader: (InputStream) -> T,
    ): T {
        var didTokenExchange = false
        while (true) {
            var currentUri = URI(initialUrl)
            var sendAuth = true
            var redirects = 0

            while (true) {
                val conn = (currentUri.toURL().openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    setRequestProperty("Accept", accept)
                    setRequestProperty("User-Agent", USER_AGENT)
                    val token = tokenHolder[0]
                    if (sendAuth && !token.isNullOrEmpty()) {
                        setRequestProperty("Authorization", "Bearer $token")
                    }
                }

                try {
                    val status = conn.responseCode
                    if (status in 200..299) {
                        return conn.inputStream.use(reader)
                    }

                    if (status in REDIRECT_CODES) {
                        if (++redirects > MAX_REDIRECTS) {
                            throw OciRegistryException("Too many redirects fetching '${ref.canonicalDisplay()}'.")
                        }
                        val location = conn.getHeaderField("Location")?.takeIf { it.isNotBlank() }
                            ?: throw OciRegistryException("Registry returned HTTP $status without Location header.")
                        val nextUri = currentUri.resolve(location)
                        if (currentUri.scheme.equals("https", ignoreCase = true) &&
                            nextUri.scheme.equals("http", ignoreCase = true)
                        ) {
                            throw OciRegistryException("Refusing insecure HTTPS -> HTTP redirect to '${nextUri.host}'.")
                        }
                        // Object-storage CDNs (Docker Hub Cloudflare R2 / S3 / GHCR Azure Blob) reject
                        // requests that carry BOTH presigned query params and an Authorization header.
                        if (!sameOriginAuthority(currentUri, nextUri)) {
                            sendAuth = false
                        }
                        currentUri = nextUri
                        continue
                    }

                    if (status == HttpURLConnection.HTTP_UNAUTHORIZED && !didTokenExchange && sendAuth) {
                        val wwwAuth = conn.getHeaderField("WWW-Authenticate")
                        val challenge = wwwAuth?.let { BearerAuthChallenge.parse(it) }
                        if (challenge != null) {
                            tokenHolder[0] = fetchBearerToken(challenge, allowHttp = ref.scheme == "http")
                            didTokenExchange = true
                            break // restart from initialUrl with the newly issued Bearer token
                        }
                    }

                    val errSnippet = readErrorSnippet(conn)
                    val hint = when (status) {
                        HttpURLConnection.HTTP_UNAUTHORIZED, HttpURLConnection.HTTP_FORBIDDEN ->
                            "Registry denied access (HTTP $status) for '${ref.canonicalDisplay()}'. Only public / anonymous-pull images are supported without credentials."
                        HttpURLConnection.HTTP_NOT_FOUND ->
                            "Image or tag not found (HTTP 404): '${ref.canonicalDisplay()}'."
                        else ->
                            "Registry returned HTTP $status for '${ref.canonicalDisplay()}'."
                    }
                    val fullMsg = if (errSnippet.isNotEmpty()) "$hint ($errSnippet)" else hint
                    throw OciRegistryException(fullMsg)
                } finally {
                    conn.disconnect()
                }
            }
        }
    }

    private fun fetchBearerToken(challenge: BearerAuthChallenge, allowHttp: Boolean): String {
        val realmUri = try {
            URI(challenge.realm)
        } catch (e: Exception) {
            throw OciRegistryException("Malformed Bearer auth realm '${challenge.realm}'.", e)
        }
        val scheme = realmUri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "https" && !(allowHttp && scheme == "http")) {
            throw OciRegistryException("Refusing non-HTTPS Bearer auth realm '${challenge.realm}'.")
        }

        val queryParts = ArrayList<String>(2)
        challenge.service?.let {
            queryParts.add("service=${URLEncoder.encode(it, Charsets.UTF_8.name())}")
        }
        challenge.scope?.let {
            queryParts.add("scope=${URLEncoder.encode(it, Charsets.UTF_8.name())}")
        }
        val tokenUrl = if (queryParts.isEmpty()) {
            challenge.realm
        } else {
            val sep = if (challenge.realm.contains('?')) '&' else '?'
            challenge.realm + sep + queryParts.joinToString("&")
        }

        val conn = (URI(tokenUrl).toURL().openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            val status = conn.responseCode
            if (status !in 200..299) {
                throw OciRegistryException("Registry token endpoint returned HTTP $status.")
            }
            val bytes = conn.inputStream.use { readBoundedBytes(it, MAX_TOKEN_BYTES) }
            val obj = parseJsonObject(bytes, "tokenResponse")
            val token = obj.optNullableString("token", "tokenResponse")?.takeIf { it.isNotBlank() }
                ?: obj.optNullableString("access_token", "tokenResponse")?.takeIf { it.isNotBlank() }
                ?: throw OciRegistryException("Registry token response did not include a token.")
            return token
        } finally {
            conn.disconnect()
        }
    }

    private fun parseJsonObject(bytes: ByteArray, ctx: String): JsonObj {
        return try {
            StrictJsonParser(String(bytes, Charsets.UTF_8), allowDuplicateKeys = true)
                .parseDocument()
                .asObject(ctx)
        } catch (e: RecipeValidationException) {
            throw OciRegistryException("Malformed $ctx JSON from registry: ${e.message}", e)
        }
    }

    companion object {
        private const val USER_AGENT = "Haven-OCI/1.0"
        private const val MAX_REDIRECTS = 6
        private const val MAX_TOKEN_BYTES = 256 * 1024
        private const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024
        private const val MAX_CONFIG_BYTES = 8 * 1024 * 1024

        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        private const val SINGLE_MANIFEST_ACCEPT_HEADER =
            "application/vnd.oci.image.manifest.v1+json, " +
                "application/vnd.docker.distribution.manifest.v2+json"

        private const val MANIFEST_ACCEPT_HEADER =
            "application/vnd.oci.image.index.v1+json, " +
                "application/vnd.docker.distribution.manifest.list.v2+json, " +
                SINGLE_MANIFEST_ACCEPT_HEADER

        private const val CONFIG_ACCEPT_HEADER =
            "application/vnd.oci.image.config.v1+json, " +
                "application/vnd.docker.container.image.v1+json, " +
                "application/json"

        internal fun ociArchFor(arch: Arch): String = when (arch) {
            Arch.AARCH64 -> "arm64"
            Arch.X86_64 -> "amd64"
            Arch.ARM -> "arm"
        }

        internal fun layerFormatForMediaType(mediaType: String): RootfsFormat {
            val mt = mediaType.lowercase(Locale.ROOT)
            return when {
                mt.contains("zstd") -> throw OciRegistryException(
                    "Image layer uses zstd compression ('$mediaType'), which is not supported yet; pick a gzip/tar image variant.",
                )
                mt.endsWith("+gzip") || mt.endsWith(".gzip") -> RootfsFormat.TAR_GZ
                mt.endsWith(".tar") || mt.isEmpty() -> RootfsFormat.TAR
                else -> throw OciRegistryException("Unsupported OCI layer mediaType '$mediaType'.")
            }
        }

        internal fun requireSha256Hex(digest: String, ctx: String): String {
            val normalized = digest.trim().lowercase(Locale.ROOT)
            if (!normalized.startsWith("sha256:") || normalized.length != 71) {
                throw OciRegistryException("Unsupported $ctx '$digest': expected sha256:<64 hex>.")
            }
            val hex = normalized.substring(7)
            if (!hex.all { it in '0'..'9' || it in 'a'..'f' }) {
                throw OciRegistryException("Malformed hex in $ctx '$digest'.")
            }
            return hex
        }

        private fun sameOriginAuthority(a: URI, b: URI): Boolean {
            val schemeA = a.scheme?.lowercase(Locale.ROOT) ?: "https"
            val schemeB = b.scheme?.lowercase(Locale.ROOT) ?: "https"
            val portA = if (a.port != -1) a.port else if (schemeA == "http") 80 else 443
            val portB = if (b.port != -1) b.port else if (schemeB == "http") 80 else 443
            return schemeA == schemeB &&
                a.host.equals(b.host, ignoreCase = true) &&
                portA == portB
        }

        private fun reportProgress(
            doneBytes: Long,
            totalBytes: Long,
            doneLayers: Int,
            totalLayers: Int,
            onProgress: (Int) -> Unit,
        ) {
            val pct = if (totalBytes > 0L) {
                ((doneBytes.coerceAtMost(totalBytes) * 100L) / totalBytes).toInt()
            } else if (totalLayers > 0) {
                (doneLayers * 100) / totalLayers
            } else {
                0
            }
            onProgress(pct.coerceIn(0, 100))
        }

        private fun readBoundedBytes(stream: InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                if (n == 0) continue
                total += n
                if (total > maxBytes) {
                    throw OciRegistryException("Registry response exceeded $maxBytes-byte safety cap.")
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }

        private fun readErrorSnippet(conn: HttpURLConnection): String {
            val errStream = conn.errorStream ?: return ""
            return runCatching {
                val bytes = errStream.use { readBoundedBytes(it, 4096) }
                String(bytes, Charsets.UTF_8).replace(Regex("\\s+"), " ").trim().take(240)
            }.getOrDefault("")
        }

        internal fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).toHexLower()

        internal fun sha256HexOfFile(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { ins ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    if (n > 0) md.update(buf, 0, n)
                }
            }
            return md.digest().toHexLower()
        }

        private fun ByteArray.toHexLower(): String {
            val chars = CharArray(size * 2)
            val hexDigits = "0123456789abcdef"
            for (i in indices) {
                val v = this[i].toInt() and 0xFF
                chars[i * 2] = hexDigits[v ushr 4]
                chars[i * 2 + 1] = hexDigits[v and 0x0F]
            }
            return String(chars)
        }
    }
}

/**
 * Auto-detect the guest [PackageFamily] of an extracted rootfs (e.g. an OCI image)
 * from `etc/os-release` (`ID` / `ID_LIKE`) or installed package-manager binaries (#863).
 */
fun detectRootfsPackageFamily(rootfsDir: File): PackageFamily {
    val osRelease = File(rootfsDir, "etc/os-release")
    if (osRelease.isFile) {
        var id = ""
        var idLike = ""
        runCatching {
            osRelease.forEachLine { raw ->
                val line = raw.trim()
                when {
                    line.startsWith("ID=") -> id = line.removePrefix("ID=").trim('"', '\'').lowercase(Locale.ROOT)
                    line.startsWith("ID_LIKE=") -> idLike = line.removePrefix("ID_LIKE=").trim('"', '\'').lowercase(Locale.ROOT)
                }
            }
        }
        val tokens = (listOf(id) + idLike.split(Regex("\\s+"))).filter { it.isNotEmpty() }
        for (tok in tokens) {
            when (tok) {
                "alpine", "postmarketos", "chimera", "wolfi", "chainguard" -> return PackageFamily.APK
                "debian", "ubuntu", "kali", "parrot", "linuxmint", "raspbian", "devuan" -> return PackageFamily.APT
                "arch", "archarm", "manjaro", "endeavouros", "cachyos" -> return PackageFamily.PACMAN
                "void" -> return PackageFamily.XBPS
                "nixos", "nix" -> return PackageFamily.NIX
            }
        }
    }
    return when {
        File(rootfsDir, "sbin/apk").exists() || File(rootfsDir, "usr/bin/apk").exists() -> PackageFamily.APK
        File(rootfsDir, "usr/bin/pacman").exists() -> PackageFamily.PACMAN
        File(rootfsDir, "usr/bin/xbps-install").exists() -> PackageFamily.XBPS
        File(rootfsDir, "nix/store").isDirectory -> PackageFamily.NIX
        else -> PackageFamily.APT
    }
}
