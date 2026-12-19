package com.mosaedi.assistant

/**
 * آلة حالات المساعد في الخلفية مع مراقب تعليق (watchdog).
 *
 * كل حالة لها مهلة قصوى؛ إن تجاوزتها دون تقدّم تُعاد الآلة إلى
 * WAKE_LISTENING ويُنطق سبب قصير بدل التجميد الصامت الذي اشتكت منه سها
 * («تعلق أغلب الوقت»). الانتقالات صريحة وقابلة للاختبار دون Android.
 */
class AssistantStateMachine(private val clock: () -> Long = { System.currentTimeMillis() }) {

    enum class State {
        /** ينتظر كلمة التنبيه في الخلفية (ميكروفون كاشف فقط، لا رفع صوت). */
        WAKE_LISTENING,
        /** قال «نعم، تفضّل» وينتظر بدء الأمر. */
        PROMPTING,
        /** يسجّل أمر المستخدم. */
        RECORDING,
        /** يحوّل الكلام لنص أو يفكّر (خادم/محلي). */
        THINKING,
        /** ينطق الرد أو سؤال التأكيد. */
        SPEAKING,
        /** ينتظر جواب التأكيد (أيوه/لا) أو إكمال معلومة ناقصة. */
        AWAITING_ANSWER,
        /** ينفّذ إجراءً داخل تطبيق آخر (واتساب/يوتيوب...). */
        EXECUTING,
        /** متوقف صراحة بطلب المستخدم. */
        STOPPED
    }

    var state: State = State.STOPPED
        private set
    private var enteredAt: Long = clock()
    var lastTransitionReason: String = ""
        private set

    companion object {
        /** مهلة كل حالة قبل اعتبارها تعليقًا. */
        fun timeoutMs(state: State): Long = when (state) {
            State.WAKE_LISTENING -> Long.MAX_VALUE // انتظار مقصود
            State.PROMPTING -> 6_000L
            State.RECORDING -> 26_000L
            State.THINKING -> 35_000L
            State.SPEAKING -> 30_000L
            State.AWAITING_ANSWER -> 15_000L
            State.EXECUTING -> 45_000L
            State.STOPPED -> Long.MAX_VALUE
        }

        private val allowed: Map<State, Set<State>> = mapOf(
            State.STOPPED to setOf(State.WAKE_LISTENING, State.PROMPTING, State.RECORDING),
            State.WAKE_LISTENING to setOf(
                State.PROMPTING, State.RECORDING, State.SPEAKING, State.STOPPED
            ),
            State.PROMPTING to setOf(State.RECORDING, State.WAKE_LISTENING, State.STOPPED),
            State.RECORDING to setOf(
                State.THINKING, State.WAKE_LISTENING, State.SPEAKING, State.STOPPED
            ),
            State.THINKING to setOf(
                State.SPEAKING, State.EXECUTING, State.AWAITING_ANSWER,
                State.WAKE_LISTENING, State.STOPPED
            ),
            State.SPEAKING to setOf(
                State.RECORDING, State.AWAITING_ANSWER, State.WAKE_LISTENING,
                State.EXECUTING, State.STOPPED
            ),
            State.AWAITING_ANSWER to setOf(
                State.RECORDING, State.THINKING, State.EXECUTING,
                State.WAKE_LISTENING, State.STOPPED
            ),
            State.EXECUTING to setOf(
                State.SPEAKING, State.WAKE_LISTENING, State.RECORDING, State.STOPPED
            )
        )
    }

    /** انتقال مشروع؟ يعيد false ويرفض الانتقال إن لم يكن مسموحًا. */
    fun transition(to: State, reason: String = ""): Boolean {
        if (to == state) {
            enteredAt = clock()
            return true
        }
        if (to !in (allowed[state] ?: emptySet())) return false
        state = to
        enteredAt = clock()
        lastTransitionReason = reason
        return true
    }

    /** فرض حالة (استرداد من تعليق/إيقاف صريح) بغض النظر عن الانتقالات. */
    fun force(to: State, reason: String = "") {
        state = to
        enteredAt = clock()
        lastTransitionReason = reason
    }

    fun elapsedMs(): Long = clock() - enteredAt

    /** هل علّقت الحالة الحالية؟ */
    fun isStuck(): Boolean = elapsedMs() > timeoutMs(state)

    /**
     * فحص المراقب الدوري: إن علّقت الحالة أعادها لانتظار كلمة التنبيه
     * وأعاد true ليُنطق سبب قصير؛ وإلا false.
     */
    fun watchdogTick(): Boolean {
        if (!isStuck()) return false
        force(State.WAKE_LISTENING, "watchdog:${state.name}")
        return true
    }

    val isBusy: Boolean
        get() = state != State.WAKE_LISTENING && state != State.STOPPED
}
