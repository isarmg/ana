package org.sarmg.ana

import android.content.Context
import kotlinx.coroutines.*

/** Session-owned queue: leaving the cloud screen does not interrupt an original download. */
internal class SessionDownloadQueue(
    private val scope: CoroutineScope,
    private val restore: suspend (RemoteAsset, String, () -> Unit) -> Unit,
) {
    private data class Request(val asset: RemoteAsset, val profile: String, val transfer: String, val current: () -> Boolean,
        val save: suspend (RemoteAsset, String, () -> Unit) -> Unit) {
        val key get() = profile to asset.id
    }
    private val pending = ArrayDeque<Request>()
    private val active = mutableMapOf<Pair<String, String>, Request>()
    private var worker: Job? = null
    private var generation = 0
    private var telemetry: Pair<String, String>? = null

    @Synchronized fun enqueue(profile: String, assets: List<RemoteAsset>, current: () -> Boolean,
        save: suspend (RemoteAsset, String, () -> Unit) -> Unit = restore): Int {
        if (!scope.isActive || !current()) return 0
        // A failed row can be visible while the old restore still cleans up its files.
        val retryable by lazy(LazyThreadSafetyMode.NONE) {
            DownloadTransfers.rows.value.asSequence().filter { it.profile == profile && it.canRetry }.map { it.id }.toSet()
        }
        val candidates = assets.distinctBy { it.id }.filter { asset ->
            val previous = active[profile to asset.id]
            previous == null || previous.transfer in retryable
        }
        val transfers = DownloadTransfers.enqueue(profile, candidates)
        candidates.forEachIndexed { index, asset ->
            val request = Request(asset, profile, transfers[index], current, save)
            active[request.key] = request
            pending.addLast(request)
        }
        if (worker == null && pending.isNotEmpty()) {
            val epoch = generation
            val job = scope.launch(start = CoroutineStart.LAZY) { drain(epoch) }
            worker = job
            job.start()
        }
        return candidates.size
    }

    @Synchronized fun cancelPending() {
        generation++
        val cancelled = worker
        worker = null
        DownloadTransfers.cancelPending(active.values.mapTo(HashSet()) { it.transfer })
        active.clear()
        pending.clear()
        telemetry?.let { TransferTelemetry.downloads.end(it.first, it.second) }
        telemetry = null
        cancelled?.cancel()
    }

    private suspend fun drain(epoch: Int) {
        val job = currentCoroutineContext().job
        var currentTelemetry: Pair<String, String>? = null
        try {
            while (true) {
                val request = synchronized(this) {
                    if (epoch != generation) return
                    if (pending.isEmpty()) {
                        worker = null
                        return
                    }
                    pending.removeFirst()
                }
                fun checkCurrent() {
                    job.ensureActive()
                    if (synchronized(this) { epoch != generation } || !request.current()) {
                        throw CancellationException("账户已退出或切换")
                    }
                }
                try {
                    checkCurrent()
                    synchronized(this) {
                        if (epoch != generation) throw CancellationException("下载队列已停止")
                        val lease = currentTelemetry?.takeIf { it.first == request.profile } ?: run {
                            currentTelemetry?.let { TransferTelemetry.downloads.end(it.first, it.second) }
                            (request.profile to TransferTelemetry.downloads.begin(request.profile)).also {
                                currentTelemetry = it
                                telemetry = it
                            }
                        }
                        TransferTelemetry.downloads.resource(request.profile, lease.second, request.transfer)
                    }
                    DownloadTransfers.update(request.transfer, phase = "正在下载")
                    request.save(request.asset, request.transfer, ::checkCurrent)
                } catch (error: Exception) {
                    DownloadTransfers.fail(request.transfer, error)
                    if (error is CancellationException && !job.isActive) throw error
                } finally {
                    synchronized(this) {
                        if (active[request.key] === request) active.remove(request.key)
                    }
                }
            }
        } finally {
            synchronized(this) {
                currentTelemetry?.let { TransferTelemetry.downloads.end(it.first, it.second) }
                if (telemetry == currentTelemetry) telemetry = null
            }
        }
    }
}

internal object DownloadQueue {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var queue: SessionDownloadQueue? = null

    @Synchronized fun enqueue(context: Context, config: SecureConfig, expected: SecureConfig.Connection,
        assets: List<RemoteAsset>): Int {
        val credentials = config.connection()
        check(credentials == expected) { "账户已改变，请重新操作" }
        if (credentials.token.isBlank()) return 0
        val app = context.applicationContext
        // Each request captures its own connection; an account change invalidates pending writes.
        val current = { config.connection() == credentials }
        val target = queue ?: SessionDownloadQueue(scope) { _, _, _ -> error("缺少下载连接") }.also { queue = it }
        return target.enqueue(credentials.profile, assets, current) { asset, transfer, checkCurrent ->
            RemoteLibrary.restore(app, BackupApi(credentials.server, credentials.token), asset,
                credentials.profile, transfer, checkCurrent)
        }
    }
    @Synchronized fun cancelPending() { queue?.cancelPending() }
}
