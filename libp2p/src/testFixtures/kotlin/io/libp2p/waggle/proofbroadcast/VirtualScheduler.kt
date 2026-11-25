package io.libp2p.waggle.proofbroadcast

import io.libp2p.waggle.WaggleScheduler
import java.util.PriorityQueue
import java.util.concurrent.Delayed
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * A single-threaded event loop on a virtual clock: tasks run in time order, and time jumps to
 * the next task. Deterministic, so simulated networks give the same result on every run.
 */
class VirtualScheduler : WaggleScheduler {

    var now = 0L
        private set

    private var sequence = 0L
    private val queue = PriorityQueue<Task>(compareBy<Task>({ it.at }, { it.sequence }))

    /** The number of tasks run so far. */
    var tasksRun = 0L
        private set

    inner class Task(val at: Long, val sequence: Long, val task: () -> Unit) : ScheduledFuture<Unit> {
        var cancelled = false
        var done = false

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            if (done) return false
            cancelled = true
            queue.remove(this)
            return true
        }

        override fun isCancelled() = cancelled
        override fun isDone() = done || cancelled
        override fun get() = Unit
        override fun get(timeout: Long, unit: TimeUnit) = Unit
        override fun getDelay(unit: TimeUnit) = unit.convert(at - now, TimeUnit.NANOSECONDS)
        override fun compareTo(other: Delayed) = getDelay(TimeUnit.NANOSECONDS).compareTo(other.getDelay(TimeUnit.NANOSECONDS))
    }

    override fun nanoTime() = now

    override fun schedule(delayNanos: Long, task: () -> Unit): ScheduledFuture<*> =
        Task(now + maxOf(0, delayNanos), sequence++, task).also { queue += it }

    override fun execute(task: () -> Unit) {
        schedule(0, task)
    }

    fun scheduleAt(at: Long, task: () -> Unit): ScheduledFuture<*> = schedule(at - now, task)

    /** Runs the tasks due by [time], then sets the clock to it. */
    fun advanceTo(time: Long) {
        while (true) {
            val next = queue.peek() ?: break
            if (next.at > time) break
            queue.poll()
            now = maxOf(now, next.at)
            next.done = true
            tasksRun++
            next.task()
        }
        now = maxOf(now, time)
    }

    fun advanceBy(nanos: Long) = advanceTo(now + nanos)

    fun advanceByMillis(millis: Long) = advanceBy(TimeUnit.MILLISECONDS.toNanos(millis))

    /** Runs what is due now, without moving the clock. */
    fun runDue() = advanceTo(now)

    /**
     * Runs tasks until [condition] holds or [limitNanos] passed.
     *
     * @return whether the condition holds
     */
    fun runUntil(limitNanos: Long, condition: () -> Boolean): Boolean {
        val deadline = now + limitNanos
        while (!condition()) {
            val next = queue.peek() ?: return false
            if (next.at > deadline) {
                now = deadline
                return condition()
            }
            advanceTo(next.at)
        }
        return true
    }

    fun pendingTasks() = queue.size
}
