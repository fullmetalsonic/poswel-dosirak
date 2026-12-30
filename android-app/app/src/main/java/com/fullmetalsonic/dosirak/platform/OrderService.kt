package com.fullmetalsonic.dosirak.platform

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.UserManager
import com.fullmetalsonic.dosirak.runtime.RuntimeProvider
import com.fullmetalsonic.dosirak.diagnostics.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.ArrayDeque

class OrderService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val queue = ArrayDeque<PendingOrder>()
    private var running: Job? = null
    private var activeKey: AlarmDispatchKey? = null
    private var activeToken: String? = null
    private var activeReference: RuntimeDiagnosticReference? = null
    private var latestStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private var diagnostics: DiagnosticSink = DiagnosticSink.NONE

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val reference = RuntimeDiagnosticReference.from(intent)
        return withRuntimeDiagnosticRun(reference) {
            startObserved(intent, startId, reference)
        }
    }

    private fun startObserved(intent: Intent?, startId: Int, reference: RuntimeDiagnosticReference): Int {
        latestStartId = startId
        val date = runCatching { LocalDate.parse(intent?.getStringExtra(EXTRA_DATE)) }.getOrNull()
        val generation = if (intent?.hasExtra(EXTRA_GENERATION) == true) intent.getLongExtra(EXTRA_GENERATION, -1L) else null
        val key = AlarmDispatchGuard.key(date, generation)
        val flightToken = intent?.getStringExtra(EXTRA_FLIGHT_TOKEN)
        // A redelivery must not release the live claim or restart its foreground service.
        if (AlarmDispatchGuard.ownsToken(flightToken, activeToken, queue.map { it.token })) return START_NOT_STICKY
        if (getSystemService(UserManager::class.java).isUserUnlocked) {
            diagnostics = runCatching { AndroidDiagnosticProvider.get(this).safe() }.getOrDefault(DiagnosticSink.NONE)
        }
        diagnostics.safeRecord(DiagnosticEvent(DiagnosticEventType.SERVICE_STARTED, DiagnosticStage.SERVICE,
            DiagnosticResult.STARTED, date = date, generation = generation))
        diagnostics.runtimeDetail(reference.runId) { SafeDetailObservation(DetailKind.SERVICE,
            stage = DiagnosticStage.SERVICE, result = DiagnosticResult.STARTED,
            generation = generation, parentRunId = reference.parentRunId, omissions = reference.omissions) }
        if (key == null || flightToken.isNullOrBlank() || !getSystemService(UserManager::class.java).isUserUnlocked ||
            !ReservationScheduler.serviceClaim(this, flightToken, key)) {
            flightToken?.let { ProcessFlightExecution.registry.release(it) }
            diagnostics.safeRecord(DiagnosticEvent(DiagnosticEventType.SERVICE_FINISHED, DiagnosticStage.SERVICE,
                DiagnosticResult.BLOCKED, date = date, generation = generation))
            if (activeToken == null && queue.isEmpty()) stopSelf(startId)
            return START_NOT_STICKY
        }
        var foregroundApiReturned = false
        try {
            val notification = OrderNotifier(this, diagnostics = diagnostics).foreground(key.date)
            diagnostics.runtimeDetail { SafeDetailObservation(DetailKind.NOTIFICATION,
                stage = DiagnosticStage.SERVICE, result = DiagnosticResult.IN_FLIGHT) }
            if (Build.VERSION.SDK_INT >= 29) startForeground(OrderNotifier.FOREGROUND_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(OrderNotifier.FOREGROUND_ID, notification)
            foregroundApiReturned = true
            diagnostics.runtimeDetail { SafeDetailObservation(DetailKind.NOTIFICATION,
                stage = DiagnosticStage.SERVICE, result = DiagnosticResult.SUCCEEDED, apiReturned = true) }
            check(ReservationScheduler.foregroundFlight(this, flightToken, key))
            if (wakeLock?.isHeld != true) {
                wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:order")
                    .apply { setReferenceCounted(false); acquire(WarmupAlarmPlanner.SERVICE_MAX_MILLIS) }
            }
        } catch (_: RuntimeException) {
            if (!foregroundApiReturned) diagnostics.runtimeDetail { SafeDetailObservation(DetailKind.NOTIFICATION,
                stage = DiagnosticStage.SERVICE, result = DiagnosticResult.FAILED, apiReturned = false) }
            diagnostics.safeRecord(DiagnosticEvent(DiagnosticEventType.SERVICE_FINISHED, DiagnosticStage.SERVICE,
                DiagnosticResult.FAILED, date = key.date, generation = key.generation))
            ReservationScheduler.finishFlight(this, flightToken)
            runCatching { OrderNotifier(this, diagnostics = diagnostics).blocked("예약 처리 서비스를 시작하지 못했습니다. 주문내역을 확인하세요.") }
            runCatching { RuntimeProvider.get(this).scheduler.reschedule() }
            if (activeToken == null && queue.isEmpty()) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (AlarmDispatchGuard.shouldEnqueue(key, activeKey, queue.map { it.key })) queue.addLast(PendingOrder(key, flightToken, reference))
        processNext()
        return START_NOT_STICKY
    }

    private fun processNext() {
        if (running?.isActive == true) return
        val task = queue.pollFirst()
        if (task == null) {
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(latestStartId)
            return
        }
        activeKey = task.key
        activeToken = task.token
        activeReference = task.reference
        running = scope.launch(DiagnosticRun.contextElement(task.reference.runId)) {
            diagnostics.runtimeDetail { SafeDetailObservation(DetailKind.ENVIRONMENT, stage = DiagnosticStage.SERVICE,
                environment = RuntimeProvider.get(this@OrderService).environment.safeObservation()) }
            diagnostics.safeRecord(DiagnosticEvent(DiagnosticEventType.SERVICE_STARTED, DiagnosticStage.SERVICE,
                DiagnosticResult.IN_FLIGHT, date = task.key.date, generation = task.key.generation))
            try {
                val result = withContext(Dispatchers.IO) { RuntimeProvider.get(this@OrderService).engine.prepareAndExecute(task.key.date, expectedGeneration = task.key.generation) }
                diagnostics.safeRecord(DiagnosticEvent(DiagnosticEventType.SERVICE_FINISHED, DiagnosticStage.SERVICE,
                    when (result.status) {
                        com.fullmetalsonic.dosirak.domain.ExecutionStatus.COMPLETED -> DiagnosticResult.SUCCEEDED
                        com.fullmetalsonic.dosirak.domain.ExecutionStatus.FAILED -> DiagnosticResult.FAILED
                        com.fullmetalsonic.dosirak.domain.ExecutionStatus.NEEDS_CHECK -> DiagnosticResult.UNKNOWN
                        com.fullmetalsonic.dosirak.domain.ExecutionStatus.SKIPPED -> DiagnosticResult.SKIPPED
                        else -> DiagnosticResult.IN_FLIGHT
                    }, DiagnosticCode.fromSiteCode(result.stage), date = task.key.date, generation = task.key.generation,
                    quantity = result.quantity, submissionPossible = result.submissionPossible))
            } catch (cancelled: CancellationException) {
                diagnostics.safeRecord(DiagnosticEvent(DiagnosticEventType.SERVICE_FINISHED, DiagnosticStage.SERVICE,
                    DiagnosticResult.CANCELLED, date = task.key.date, generation = task.key.generation))
                throw cancelled
            } catch (_: Exception) {
                diagnostics.safeRecord(DiagnosticEvent(DiagnosticEventType.SERVICE_FINISHED, DiagnosticStage.SERVICE,
                    DiagnosticResult.FAILED, date = task.key.date, generation = task.key.generation))
                OrderNotifier(this@OrderService, diagnostics = diagnostics).blocked("예약 처리가 중단되었습니다. 결과를 확인하기 전 새로 신청하지 마세요.")
            } finally {
                if (isActiveService()) {
                    runCatching { withContext(NonCancellable + Dispatchers.IO) {
                        ReservationScheduler.finishFlight(this@OrderService, task.token)
                        RuntimeProvider.get(this@OrderService).scheduler.reschedule()
                    } }
                    activeKey = null
                    activeToken = null
                    activeReference = null
                    running = null
                    processNext()
                }
            }
        }
    }

    private fun isActiveService() = scope.coroutineContext[Job]?.isActive == true

    override fun onTimeout(startId: Int, fgsType: Int) {
        withRuntimeDiagnosticRun(activeReference ?: RuntimeDiagnosticReference.from(null as String?)) { timeoutObserved() }
    }

    private fun timeoutObserved() {
        diagnostics.safeRecord(DiagnosticEvent(DiagnosticEventType.SERVICE_FINISHED, DiagnosticStage.SERVICE,
            DiagnosticResult.BLOCKED, date = activeKey?.date, generation = activeKey?.generation))
        OrderNotifier(this, diagnostics = diagnostics).blocked("Android의 처리 시간 제한으로 중단되었습니다. 전송 여부를 주문내역에서 확인하세요.")
        val finishedFlights = finishActiveFlights()
        scope.cancel()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (finishedFlights) runCatching { RuntimeProvider.get(this).scheduler.reschedule() }
        stopSelf()
    }

    override fun onDestroy() {
        val finishedFlights = finishActiveFlights()
        scope.cancel()
        releaseWakeLock()
        if (finishedFlights) runCatching { RuntimeProvider.get(this).scheduler.reschedule() }
        super.onDestroy()
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun finishActiveFlights(): Boolean {
        val hadFlights = activeToken != null || queue.isNotEmpty()
        activeToken?.let { ReservationScheduler.finishFlight(this, it) }
        queue.forEach { ReservationScheduler.finishFlight(this, it.token) }
        activeToken = null
        activeKey = null
        activeReference = null
        queue.clear()
        return hadFlights
    }

    private data class PendingOrder(val key: AlarmDispatchKey, val token: String, val reference: RuntimeDiagnosticReference)

    companion object {
        const val EXTRA_DATE = "order_date"
        const val EXTRA_GENERATION = "order_generation"
        const val EXTRA_FLIGHT_TOKEN = "flight_token"
    }
}
