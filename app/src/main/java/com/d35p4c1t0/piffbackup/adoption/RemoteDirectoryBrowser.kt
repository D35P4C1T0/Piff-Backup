package com.d35p4c1t0.piffbackup.adoption

import android.content.Context
import com.d35p4c1t0.piffbackup.backup.RemoteRelativePath
import com.d35p4c1t0.piffbackup.data.StorageBoxProfileEntity
import com.d35p4c1t0.piffbackup.onboarding.KnownHostStore
import com.d35p4c1t0.piffbackup.onboarding.OnboardingConnection
import com.d35p4c1t0.piffbackup.onboarding.OnboardingCredentialManager
import com.d35p4c1t0.piffbackup.onboarding.isValidStorageBoxBackupRoot
import com.d35p4c1t0.piffbackup.rsync.NativeProcessRunner
import com.d35p4c1t0.piffbackup.rsync.NativeTool
import com.d35p4c1t0.piffbackup.rsync.NativeToolLocator
import com.d35p4c1t0.piffbackup.rsync.RunningNativeProcess
import com.d35p4c1t0.piffbackup.rsync.StrictSshCommand
import com.d35p4c1t0.piffbackup.rsync.StrictSshConfig
import java.io.File

data class RemoteDirectory(
    val name: String,
    val relativePath: String,
    val isDirectory: Boolean = true,
)

interface RemoteDirectoryBrowser {
    fun listTopLevel(connection: OnboardingConnection): List<RemoteDirectory>
    fun list(profile: StorageBoxProfileEntity, parent: RemoteRelativePath): List<RemoteDirectory>
    fun listEntries(profile: StorageBoxProfileEntity, parent: RemoteRelativePath): List<RemoteDirectory> = list(profile, parent)
    fun cancel()
}

class NativeRemoteDirectoryBrowser(
    context: Context,
    private val credentials: OnboardingCredentialManager,
    private val knownHosts: KnownHostStore,
    private val runner: NativeProcessRunner = NativeProcessRunner(),
) : RemoteDirectoryBrowser {
    private val locator = NativeToolLocator(context)

    @Volatile
    private var running: RunningNativeProcess? = null

    override fun listTopLevel(connection: OnboardingConnection): List<RemoteDirectory> {
        val restricted = connection.endpoint.provider == com.d35p4c1t0.piffbackup.transport.RsyncTargetProvider.HETZNER
        return listWithConnection(
            username = connection.endpoint.username,
            hostname = connection.endpoint.hostname,
            port = connection.endpoint.port,
            profileId = connection.enrollmentId,
            credentialReference = connection.credentialReference,
            parent = null,
            parseLine = { line -> RemoteDirectoryListParser.parseTopLevelLine(line, restricted) },
            sort = { entries -> entries.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }) },
        )
    }

    override fun list(profile: StorageBoxProfileEntity, parent: RemoteRelativePath): List<RemoteDirectory> =
        listProfileEntries(profile, parent, directoriesOnly = true)

    override fun listEntries(
        profile: StorageBoxProfileEntity,
        parent: RemoteRelativePath,
    ): List<RemoteDirectory> = listProfileEntries(profile, parent, directoriesOnly = false)

    private fun listProfileEntries(
        profile: StorageBoxProfileEntity,
        parent: RemoteRelativePath,
        directoriesOnly: Boolean,
    ): List<RemoteDirectory> {
        require(profile.setupCompleted) { "Storage Box setup is incomplete" }
        require(RemoteRelativePath.create(profile.remoteBasePath).isSameOrAncestorOf(parent)) {
            "Remote browser escaped the configured backup root"
        }
        return listWithConnection(
            username = profile.username,
            hostname = profile.hostname,
            port = profile.port,
            profileId = profile.id.also {
                knownHosts.write(it, profile.hostname,
                    com.d35p4c1t0.piffbackup.onboarding.HostKeyPin.parse(requireNotNull(profile.pinnedHostKey)))
            },
            credentialReference = requireNotNull(profile.encryptedCredentialRef) {
                "Credential reference is missing"
            },
            parent = parent,
            parseLine = { line -> RemoteDirectoryListParser.parseEntryLine(parent, line, directoriesOnly) },
            sort = { entries ->
                entries.sortedWith(
                    compareByDescending<RemoteDirectory> { it.isDirectory }.thenBy { it.name.lowercase() },
                )
            },
        )
    }

    private fun listWithConnection(
        username: String,
        hostname: String,
        port: Int,
        profileId: String,
        credentialReference: String,
        parent: RemoteRelativePath?,
        parseLine: (String) -> RemoteDirectory?,
        sort: (List<RemoteDirectory>) -> List<RemoteDirectory>,
    ): List<RemoteDirectory> = credentials.withPrivateKey(credentialReference) { privateKey ->
            val ssh = StrictSshConfig(
                username = username,
                hostname = hostname,
                port = port,
                identityFile = privateKey,
                sshHomeDirectory = knownHosts.homeDirectory(profileId),
            )
            val parser = RemoteDirectoryStreamParser(parseLine)
            val process = runner.start(
                command = if (parent == null) {
                    RemoteDirectoryListCommand.buildTopLevel(
                        rsyncExecutable = locator.require(NativeTool.RSYNC),
                        sshExecutable = locator.require(NativeTool.SSH_CLIENT),
                        ssh = ssh,
                    )
                } else {
                    RemoteDirectoryListCommand.build(
                        rsyncExecutable = locator.require(NativeTool.RSYNC),
                        sshExecutable = locator.require(NativeTool.SSH_CLIENT),
                        ssh = ssh,
                        parent = parent,
                    )
                },
                workingDirectory = ssh.sshHomeDirectory,
                environment = StrictSshCommand.environment(ssh) + mapOf("LC_ALL" to "C"),
                onStdoutChunk = parser::accept,
            )
            running = process
            val result = try {
                process.await(COMMAND_TIMEOUT_MILLIS)
            } finally {
                running = null
            }
            require(!result.timedOut && !result.cancelled && result.exitCode == 0) {
                "Remote folder listing failed"
            }
            sort(parser.finish())
        }

    override fun cancel() {
        running?.let { process -> browserCancellationExecutor.execute { process.cancel() } }
    }

    private companion object {
        const val COMMAND_TIMEOUT_MILLIS = 60_000L
    }
}

object RemoteDirectoryListCommand {
    fun build(
        rsyncExecutable: File,
        sshExecutable: File,
        ssh: StrictSshConfig,
        parent: RemoteRelativePath,
    ): List<String> = buildForPath(rsyncExecutable, sshExecutable, ssh, parent.pathWithTrailingSlash)

    fun buildTopLevel(
        rsyncExecutable: File,
        sshExecutable: File,
        ssh: StrictSshConfig,
    ): List<String> = buildForPath(rsyncExecutable, sshExecutable, ssh, "./")

    private fun buildForPath(
        rsyncExecutable: File,
        sshExecutable: File,
        ssh: StrictSshConfig,
        remotePath: String,
    ): List<String> = listOf(
        rsyncExecutable.path,
        "--list-only",
        "--dirs",
        "--protect-args",
        "--outbuf=L",
        "--timeout=60",
        "--rsh=${StrictSshCommand.rsyncRemoteShell(sshExecutable, ssh)}",
        "--",
        "${ssh.username}@${ssh.hostname}:$remotePath",
    )
}

object RemoteDirectoryListParser {
    private val record = Regex(
        "^d.{9}\\s+[0-9][0-9,]*\\s+[0-9]{4}/[0-9]{2}/[0-9]{2}\\s+" +
            "[0-9]{2}:[0-9]{2}:[0-9]{2} (.*)\\r?$",
    )
    private val entryRecord = Regex(
        "^([d-]).{9}\\s+[0-9][0-9,]*\\s+[0-9]{4}/[0-9]{2}/[0-9]{2}\\s+" +
            "[0-9]{2}:[0-9]{2}:[0-9]{2} (.*)\\r?$",
    )

    fun parse(parent: RemoteRelativePath, output: String): List<RemoteDirectory> =
        output.lineSequence()
            .mapNotNull { line -> parseEntryLine(parent, line, directoriesOnly = true) }
            .distinctBy { it.relativePath }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            .toList()

    fun parseTopLevel(output: String, restricted: Boolean = true): List<RemoteDirectory> =
        output.lineSequence()
            .mapNotNull { line -> parseTopLevelLine(line, restricted) }
            .distinctBy { it.relativePath }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            .toList()

    fun parseEntries(parent: RemoteRelativePath, output: String): List<RemoteDirectory> =
        output.lineSequence()
            .mapNotNull { line -> parseEntryLine(parent, line, directoriesOnly = false) }
            .distinctBy { it.relativePath }
            .sortedWith(compareByDescending<RemoteDirectory> { it.isDirectory }.thenBy { it.name.lowercase() })
            .toList()

    internal fun parseTopLevelLine(line: String, restricted: Boolean = true): RemoteDirectory? {
        val match = record.matchEntire(line) ?: return null
        val name = match.groupValues[1].removeSuffix("/")
        if (!isSafeChildName(name)) return null
        val path = RemoteRelativePath.create(name)
        return path.takeIf { !restricted || isValidStorageBoxBackupRoot(it) }?.let { RemoteDirectory(name, it.value) }
    }

    internal fun parseEntryLine(
        parent: RemoteRelativePath,
        line: String,
        directoriesOnly: Boolean = false,
    ): RemoteDirectory? {
        val match = entryRecord.matchEntire(line) ?: return null
        val isDirectory = match.groupValues[1] == "d"
        if (directoriesOnly && !isDirectory) return null
        val name = match.groupValues[2].removeSuffix("/")
        if (!isSafeChildName(name)) return null
        return RemoteDirectory(name, RemoteRelativePath.create("${parent.value}/$name").value, isDirectory)
    }

    private fun isSafeChildName(value: String): Boolean =
        value.isNotEmpty() && value != "." && value != ".." && '/' !in value && '\u0000' !in value &&
            '\r' !in value && '\n' !in value
}

internal class RemoteDirectoryStreamParser(
    private val parseLine: (String) -> RemoteDirectory?,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    private val pending = StringBuilder()
    private val entries = LinkedHashMap<String, RemoteDirectory>()
    private var overflowed = false

    @Synchronized
    fun accept(chunk: String) {
        if (overflowed) return
        for (character in chunk) {
            if (character == '\r' || character == '\n') {
                parsePending()
                if (overflowed) return
            } else if (pending.length < MAX_LINE_LENGTH) {
                pending.append(character)
            }
        }
    }

    @Synchronized
    fun finish(): List<RemoteDirectory> {
        if (!overflowed) parsePending()
        require(!overflowed) { "Remote folder listing was too large" }
        return entries.values.toList()
    }

    private fun parsePending() {
        if (pending.isEmpty()) return
        val line = pending.toString()
        pending.setLength(0)
        val entry = parseLine(line) ?: return
        if (entry.relativePath !in entries) {
            if (entries.size >= maxEntries) {
                overflowed = true
                return
            }
            entries[entry.relativePath] = entry
        }
    }

    private companion object {
        const val MAX_LINE_LENGTH = 8 * 1024
        const val MAX_ENTRIES = 50_000
    }
}

private val browserCancellationExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
