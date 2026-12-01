package com.scalper.bot.agents

import com.scalper.bot.risk.OrderIntent
import com.scalper.bot.risk.RiskGuard
import com.scalper.bot.strategy.AtrPct
import com.scalper.bot.strategy.BacktestConfig
import com.scalper.bot.strategy.BacktestResult
import com.scalper.bot.strategy.Backtester
import com.scalper.bot.strategy.Close
import com.scalper.bot.strategy.Condition
import com.scalper.bot.strategy.CompiledStrategy
import com.scalper.bot.strategy.Const
import com.scalper.bot.strategy.Ema
import com.scalper.bot.strategy.Indicators
import com.scalper.bot.strategy.Op
import com.scalper.bot.strategy.Roc
import com.scalper.bot.strategy.Rsi
import com.scalper.bot.strategy.Series
import com.scalper.bot.strategy.Sma
import com.scalper.bot.strategy.StrategySpec
import com.scalper.bot.strategy.StrategyValidator
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class AgentRole(val label: String) {
    RESEARCHER("Research Agent"),
    CODER("Strategy Coder"),
    TESTER("Backtest Agent"),
    TRADER("Execution Agent"),
    REVIEWER("Review Agent")
}

enum class Regime { TRENDING_UP, TRENDING_DOWN, RANGING, VOLATILE }

data class PhaseLog(val role: AgentRole, val text: String)

enum class CycleDecision { TRADE, NO_TRADE, HOLD, BLOCKED }

data class Research(val regime: Regime, val atrPct: Double, val slopePct: Double)

data class Gates(
    val minTradesInSample: Int = 15,
    val minTradesOutOfSample: Int = 6,
    val minPfInSample: Double = 1.3,
    val minPfOutOfSample: Double = 1.15,
    val maxDrawdownPct: Double = 8.0,
    val minOosToIsPfRatio: Double = 0.6,
    val inSampleFraction: Double = 0.7
)

data class Scored(val spec: StrategySpec, val inSample: BacktestResult, val outOfSample: BacktestResult, val score: Double)

data class CycleReport(
    val phases: List<PhaseLog>,
    val research: Research?,
    val chosen: Scored?,
    val decision: CycleDecision,
    val side: String?,
    val intent: OrderIntent?
)

object AgentCycle {
    private const val MAX_SL_PCT = 2.0

    // ---- Research -------------------------------------------------------------------------------
    fun research(s: Series): Research? {
        if (s.size < 120) return null
        val e20 = Indicators.ema(s.c, 20)
        val e50 = Indicators.ema(s.c, 50)
        val atr = Indicators.atr(s.h, s.l, s.c, 14)
        val i = s.size - 2 // last CLOSED candle
        if (e20[i].isNaN() || e50[i].isNaN() || atr[i].isNaN() || s.c[i] == 0.0) return null
        val atrPct = atr[i] / s.c[i] * 100.0
        val slope = (e20[i] - e50[i]) / s.c[i] * 100.0
        val regime = when {
            atrPct > 2.5 -> Regime.VOLATILE
            abs(slope) > 0.5 * atrPct -> if (slope > 0) Regime.TRENDING_UP else Regime.TRENDING_DOWN
            else -> Regime.RANGING
        }
        return Research(regime, atrPct, slope)
    }

    // ---- Code: agents author strategies in the sandboxed DSL --------------------------------------
    fun generate(r: Research): List<StrategySpec> {
        val slBase = min(max(r.atrPct * 1.2, 0.15), MAX_SL_PCT / 1.5)
        val families = mutableListOf<List<StrategySpec>>()
        val trend = ArrayList<StrategySpec>()
        val meanRev = ArrayList<StrategySpec>()
        val momentum = ArrayList<StrategySpec>()
        val slSet = listOf(slBase, slBase * 1.5)
        val rrSet = listOf(1.5, 2.0)

        for (sl in slSet) for (rr in rrSet) {
            val tp = sl * rr
            for ((f, sIdx) in listOf(9 to 21, 12 to 26, 20 to 50)) {
                trend += StrategySpec(
                    id = "TREND-EMA$f/$sIdx-SL${r2(sl)}-RR$rr", family = "trend",
                    longEntry = listOf(Condition(Ema(f), Op.CROSS_ABOVE, Ema(sIdx)), Condition(Rsi(14), Op.GT, Const(50.0))),
                    shortEntry = listOf(Condition(Ema(f), Op.CROSS_BELOW, Ema(sIdx)), Condition(Rsi(14), Op.LT, Const(50.0))),
                    tpPct = tp, slPct = sl, maxBars = 60
                )
            }
            for ((lo, hi) in listOf(25.0 to 75.0, 30.0 to 70.0)) {
                meanRev += StrategySpec(
                    id = "MREV-RSI${lo.toInt()}/${hi.toInt()}-SL${r2(sl)}-RR$rr", family = "meanrev",
                    longEntry = listOf(Condition(Rsi(14), Op.CROSS_ABOVE, Const(lo))),
                    shortEntry = listOf(Condition(Rsi(14), Op.CROSS_BELOW, Const(hi))),
                    tpPct = tp, slPct = sl, maxBars = 40
                )
            }
            for (k in listOf(1.0, 2.0)) {
                val x = r2(r.atrPct * k)
                momentum += StrategySpec(
                    id = "MOM-ROC10-$x-SL${r2(sl)}-RR$rr", family = "momentum",
                    longEntry = listOf(Condition(Roc(10), Op.GT, Const(x)), Condition(Close, Op.GT, Sma(50))),
                    shortEntry = listOf(Condition(Roc(10), Op.LT, Const(-x)), Condition(Close, Op.LT, Sma(50))),
                    tpPct = tp, slPct = sl, maxBars = 50
                )
            }
        }
        // Family order follows the researched regime, but every family is still tested.
        when (r.regime) {
            Regime.TRENDING_UP, Regime.TRENDING_DOWN -> { families += trend; families += momentum; families += meanRev }
            Regime.RANGING -> { families += meanRev; families += trend; families += momentum }
            Regime.VOLATILE -> { families += momentum; families += trend; families += meanRev }
        }
        return families.flatten().filter { StrategyValidator.validate(it, MAX_SL_PCT).isEmpty() }.distinctBy { it.id }
    }

    private fun r2(d: Double) = Math.round(d * 100.0) / 100.0

    // ---- Test: in-sample AND out-of-sample gates --------------------------------------------------
    fun passes(isR: BacktestResult, oosR: BacktestResult, g: Gates): Boolean =
        isR.trades >= g.minTradesInSample &&
            oosR.trades >= g.minTradesOutOfSample &&
            isR.profitFactor >= g.minPfInSample &&
            oosR.profitFactor >= g.minPfOutOfSample &&
            oosR.netPct > 0.0 &&
            isR.netPct > 0.0 &&
            max(isR.maxDrawdownPct, oosR.maxDrawdownPct) <= g.maxDrawdownPct &&
            oosR.profitFactor >= g.minOosToIsPfRatio * isR.profitFactor

    fun test(s: Series, specs: List<StrategySpec>, g: Gates = Gates(), cfg: BacktestConfig = BacktestConfig()): List<Scored> {
        val split = (s.size * g.inSampleFraction).toInt()
        return specs.mapNotNull { spec ->
            val isR = Backtester.run(s, spec, cfg, 0, split)
            val oosR = Backtester.run(s, spec, cfg, split, s.size)
            if (passes(isR, oosR, g)) Scored(spec, isR, oosR, min(isR.profitFactor, oosR.profitFactor)) else null
        }.sortedByDescending { it.score }
    }

    // ---- Full cycle ---------------------------------------------------------------------------------
    fun run(
        s: Series,
        symbol: String,
        broker: String,
        capitalUsd: Double,
        leverage: Int,
        leadAgent: String,
        book: StrategyBook,
        risk: RiskGuard,
        requireProven: Boolean,
        gates: Gates = Gates()
    ): CycleReport {
        val log = mutableListOf<PhaseLog>()
        fun say(role: AgentRole, text: String) { log += PhaseLog(role, text) }

        // 1. Research
        val res = research(s)
        if (res == null) {
            say(AgentRole.RESEARCHER, "$leadAgent: not enough clean candles for $symbol; standing aside to protect capital.")
            return CycleReport(log, null, null, CycleDecision.NO_TRADE, null, null)
        }
        say(AgentRole.RESEARCHER, "$symbol regime ${res.regime}, ATR ${"%.2f".format(res.atrPct)}%, EMA20-50 gap ${"%.2f".format(res.slopePct)}%.")

        // 2. Code
        val candidates = generate(res).filter { !book.isDemoted(it.id) }
        say(AgentRole.CODER, "Authored ${candidates.size} sandboxed strategies (every one has a mandatory stop-loss).")

        // 3. Test
        val passed = test(s, candidates, gates)
        passed.forEach { book.register(it.spec, it.inSample) }
        val tradable = passed.filter { book.isTradable(it.spec.id, requireProven) }
        say(AgentRole.TESTER, "${passed.size}/${candidates.size} passed in-sample and out-of-sample gates; ${tradable.size} eligible" +
            if (requireProven) " (live mode: PROVEN only)." else ".")

        // 5. Review (runs every cycle, before any decision, so a failing strategy cannot trade again)
        val changes = book.review()
        if (changes.isEmpty()) say(AgentRole.REVIEWER, "No strategy status changes.")
        changes.forEach { say(AgentRole.REVIEWER, "${it.id}: ${it.from} -> ${it.to} (${it.reason}).") }
        val tradableAfter = tradable.filter { book.isTradable(it.spec.id, requireProven) }

        // 4. Trade
        val best = tradableAfter.firstOrNull()
        if (best == null) {
            say(AgentRole.TRADER, "No strategy cleared every gate. NO TRADE (capital preserved).")
            return CycleReport(log, res, null, CycleDecision.NO_TRADE, null, null)
        }
        val sig = CompiledStrategy(best.spec, s).signalAt(s.size - 2)
        if (sig == 0) {
            say(AgentRole.TRADER, "${StrategyValidator.describe(best.spec)} approved (IS PF ${"%.2f".format(best.inSample.profitFactor)}, OOS PF ${"%.2f".format(best.outOfSample.profitFactor)}) but has no entry signal now. HOLD.")
            return CycleReport(log, res, best, CycleDecision.HOLD, null, null)
        }
        val side = if (sig > 0) "LONG" else "SHORT"
        val intent = OrderIntent(symbol, broker, side, capitalUsd, leverage, best.spec.tpPct, best.spec.slPct)
        val verdict = risk.evaluate(intent)
        if (!verdict.allowed) {
            say(AgentRole.TRADER, "Signal $side from ${best.spec.id} blocked by risk guard: ${verdict.reasons.joinToString(" ")}")
            return CycleReport(log, res, best, CycleDecision.BLOCKED, side, intent)
        }
        say(AgentRole.TRADER, "$side ${StrategyValidator.describe(best.spec)} cleared all gates (IS PF ${"%.2f".format(best.inSample.profitFactor)}, OOS PF ${"%.2f".format(best.outOfSample.profitFactor)}).")
        return CycleReport(log, res, best, CycleDecision.TRADE, side, intent)
    }
}
