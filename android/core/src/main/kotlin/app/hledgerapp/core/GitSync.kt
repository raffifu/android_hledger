package app.hledgerapp.core

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.MergeResult
import org.eclipse.jgit.api.ResetCommand
import org.eclipse.jgit.diff.DiffAlgorithm
import org.eclipse.jgit.diff.RawText
import org.eclipse.jgit.diff.RawTextComparator
import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.merge.MergeAlgorithm
import org.eclipse.jgit.merge.MergeChunk
import org.eclipse.jgit.merge.MergeStrategy
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.transport.CredentialsProvider
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import org.eclipse.jgit.treewalk.TreeWalk
import java.io.File

/** How the phone signs in to the git remote: an HTTPS user name and a token (GitHub, Gitea, Forgejo...). */
data class GitAuth(val username: String, val token: String) {
    fun provider(): CredentialsProvider = UsernamePasswordCredentialsProvider(username.ifBlank { "git" }, token)
}

data class GitAuthor(val name: String, val email: String)

data class SyncState(val ahead: Int, val behind: Int, val branch: String, val head: String?)

sealed interface PullResult {
    data object UpToDate : PullResult
    data object FastForward : PullResult
    /** Both sides added entries; [unioned] lists journal files whose lines were combined. */
    data class Merged(val unioned: List<String>) : PullResult
    /** A conflict outside journal files, or a merge we can't do safely. Nothing changed locally. */
    data class Conflict(val paths: List<String>) : PullResult
}

/**
 * Keeps a clone of the journal repository in the app's own storage.
 *
 * Merges use the same rule as git's `merge=union`: when both sides changed the same place in a journal file,
 * both sets of lines are kept (ours first). rledger's strict check runs after every merge to catch anything
 * that combined badly. JGit doesn't apply the union driver from .gitattributes by itself, so it is done here.
 */
class GitSync(
    private val dir: File,
    private val author: () -> GitAuthor,
    private val auth: () -> GitAuth?,
    private val isJournal: (String) -> Boolean = { p ->
        p.endsWith(".beancount") || p.endsWith(".bean")
    },
) {
    init { prepare }

    val exists: Boolean get() = File(dir, ".git").isDirectory

    private fun open(): Git = Git.open(dir)

    fun cloneFrom(url: String, branch: String? = null) {
        require(!exists) { "a repository already exists in ${dir.absolutePath}" }
        dir.mkdirs()
        val cmd = Git.cloneRepository().setURI(url).setDirectory(dir)
        auth()?.let { cmd.setCredentialsProvider(it.provider()) }
        if (!branch.isNullOrBlank()) cmd.setBranch(branch)
        cmd.call().close()
    }

    fun state(): SyncState = open().use { git ->
        val repo = git.repository
        val branch = repo.branch
        val local = repo.resolve(Constants.HEAD)
        val remote = repo.resolve("refs/remotes/origin/$branch")
        var ahead = 0
        var behind = 0
        if (local != null && remote != null) {
            RevWalk(repo).use { w ->
                ahead = count(w, local, remote)
            }
            RevWalk(repo).use { w ->
                behind = count(w, remote, local)
            }
        }
        // A remote with no branch yet (a new empty repository): everything we have is still to push.
        if (local != null && remote == null) ahead = RevWalk(repo).use { w -> w.markStart(w.parseCommit(local)); w.count() }
        SyncState(ahead, behind, branch, local?.name)
    }

    private fun count(w: RevWalk, from: ObjectId, notIn: ObjectId): Int {
        w.markStart(w.parseCommit(from))
        w.markUninteresting(w.parseCommit(notIn))
        return w.count()
    }

    /** Commits [paths] (relative to the repository) with [message]. Returns false when there was nothing to commit. */
    fun commit(paths: List<String>, message: String): Boolean = open().use { git ->
        val add = git.add()
        paths.forEach { add.addFilepattern(it) }
        add.call()
        if (git.status().call().let { it.added.isEmpty() && it.changed.isEmpty() }) return false
        val who = author()
        val ident = PersonIdent(who.name, who.email)
        git.commit().setMessage(message).setAuthor(ident).setCommitter(ident).setSign(false).call()
        true
    }

    fun fetch() = open().use { git ->
        val cmd = git.fetch().setRemote("origin")
        auth()?.let { cmd.setCredentialsProvider(it.provider()) }
        cmd.call()
    }

    /** Fetches and merges origin's branch into ours, combining journal lines like `merge=union`. */
    fun pull(): PullResult = open().use { git ->
        val repo = git.repository
        fetch()
        val branch = repo.branch
        val remote = repo.resolve("refs/remotes/origin/$branch") ?: return PullResult.UpToDate
        val st = state()
        if (st.behind == 0) return PullResult.UpToDate
        val head = repo.resolve(Constants.HEAD)
        val r = git.merge().include(remote).setStrategy(MergeStrategy.RECURSIVE).setCommit(true)
            .setMessage("Merge entries from origin/$branch").call()
        when (r.mergeStatus) {
            MergeResult.MergeStatus.FAST_FORWARD, MergeResult.MergeStatus.FAST_FORWARD_SQUASHED -> PullResult.FastForward
            MergeResult.MergeStatus.ALREADY_UP_TO_DATE -> PullResult.UpToDate
            MergeResult.MergeStatus.MERGED, MergeResult.MergeStatus.MERGED_NOT_COMMITTED -> PullResult.Merged(emptyList())
            MergeResult.MergeStatus.CONFLICTING -> resolveWithUnion(git, repo, head, remote, r.conflicts?.keys?.toList() ?: emptyList())
            else -> {
                git.reset().setMode(ResetCommand.ResetType.HARD).setRef(head.name).call()
                PullResult.Conflict(r.failingPaths?.keys?.toList() ?: emptyList())
            }
        }
    }

    private fun resolveWithUnion(git: Git, repo: Repository, head: ObjectId, remote: ObjectId, conflicts: List<String>): PullResult {
        val notJournal = conflicts.filterNot(isJournal)
        if (notJournal.isNotEmpty()) {
            git.reset().setMode(ResetCommand.ResetType.HARD).setRef(head.name).call()
            return PullResult.Conflict(notJournal)
        }
        val base = mergeBase(repo, head, remote)
        for (path in conflicts) {
            val ours = blob(repo, head, path)
            val theirs = blob(repo, remote, path)
            val old = base?.let { blob(repo, it, path) } ?: ByteArray(0)
            File(dir, path).writeBytes(UnionMerge.merge(old, ours, theirs))
        }
        val add = git.add()
        conflicts.forEach { add.addFilepattern(it) }
        add.call()
        val who = author()
        val ident = PersonIdent(who.name, who.email)
        git.commit().setMessage("Merge entries from origin/${repo.branch} (union of journal lines)")
            .setAuthor(ident).setCommitter(ident).setSign(false).call()
        return PullResult.Merged(conflicts)
    }

    private fun mergeBase(repo: Repository, a: ObjectId, b: ObjectId): ObjectId? = RevWalk(repo).use { w ->
        w.revFilter = org.eclipse.jgit.revwalk.filter.RevFilter.MERGE_BASE
        w.markStart(w.parseCommit(a))
        w.markStart(w.parseCommit(b))
        w.next()?.id
    }

    private fun blob(repo: Repository, commit: ObjectId, path: String): ByteArray = RevWalk(repo).use { w ->
        val tree = w.parseCommit(commit).tree
        TreeWalk.forPath(repo, path, tree)?.use { tw -> repo.open(tw.getObjectId(0)).bytes } ?: ByteArray(0)
    }

    sealed interface PushResult {
        data object Pushed : PushResult
        data object NothingToPush : PushResult
        /** The remote moved on; pull (and check) first, then push again. */
        data object Rejected : PushResult
        data class Failed(val message: String) : PushResult
    }

    fun push(): PushResult = open().use { git ->
        if (state().ahead == 0) return PushResult.NothingToPush
        val cmd = git.push().setRemote("origin")
        auth()?.let { cmd.setCredentialsProvider(it.provider()) }
        val results = cmd.call()
        val updates = results.flatMap { it.remoteUpdates }
        return when {
            updates.all { it.status == RemoteRefUpdate.Status.OK || it.status == RemoteRefUpdate.Status.UP_TO_DATE } -> PushResult.Pushed
            updates.any { it.status == RemoteRefUpdate.Status.REJECTED_NONFASTFORWARD || it.status == RemoteRefUpdate.Status.REJECTED_REMOTE_CHANGED } -> PushResult.Rejected
            else -> PushResult.Failed(updates.joinToString { "${it.remoteName}: ${it.status} ${it.message ?: ""}".trim() })
        }
    }

    /** Puts back the last committed version of [path], for undoing a write that failed its check. */
    fun restore(path: String) = open().use { git -> git.checkout().addPath(path).call() }

    fun hasUncommitted(): Boolean = open().use { git -> !git.status().call().isClean }

    companion object {
        /**
         * JGit would register its cache statistics with JMX, which Android doesn't have
         * (java.lang.management is missing there and the error isn't caught). Turn that off once.
         */
        private val prepare: Unit by lazy {
            org.eclipse.jgit.storage.file.WindowCacheConfig().apply { exposeStatsViaJmx = false }.install()
        }

        fun conflictsIn(dir: File): Boolean = DirCache.read(File(dir, ".git/index"), org.eclipse.jgit.util.FS.DETECTED).hasUnmergedPaths()
    }
}

/** git's union merge driver for text: clean hunks as usual, conflicting hunks keep both sides, ours first. */
object UnionMerge {
    fun merge(base: ByteArray, ours: ByteArray, theirs: ByteArray): ByteArray {
        val texts = listOf(RawText(base), RawText(ours), RawText(theirs))
        val result = MergeAlgorithm(DiffAlgorithm.getAlgorithm(DiffAlgorithm.SupportedAlgorithm.HISTOGRAM))
            .merge(RawTextComparator.DEFAULT, texts[0], texts[1], texts[2])
        val out = StringBuilder()
        for (chunk: MergeChunk in result) {
            val seq = texts[chunk.sequenceIndex]
            for (i in chunk.begin until chunk.end) out.append(seq.getString(i)).append('\n')
        }
        // Keep "no newline at end" only when every side lacked it.
        val all = listOf(base, ours, theirs).filter { it.isNotEmpty() }
        if (all.isNotEmpty() && all.all { it.last() != '\n'.code.toByte() } && out.endsWith("\n")) out.setLength(out.length - 1)
        return out.toString().toByteArray(Charsets.UTF_8)
    }
}
