package com.scalper.bot.agents

import com.scalper.bot.AppGraph
import com.scalper.bot.data.ExecutionRepository
import com.scalper.bot.data.MarketRepository
import com.scalper.bot.strategy.Series

/** Fetches real candles and runs the five-role cycle. Returns null when no real candles exist (simulation only). */
object AgentCycleRunner {
    suspend fun run(
        symbol: String,
        broker: String,
        capitalUsd: Double,
        leverage: Int,
        leadAgent: String,
        interval: String = "5m"
    ): CycleReport? {
        val klines = MarketRepository.klines(symbol, broker, interval, 500)
        if (klines.size < 120) return null
        val requireProven = ExecutionRepository.backendMode() == "live"
        return AgentCycle.run(
            s = Series.from(klines),
            symbol = symbol,
            broker = broker,
            capitalUsd = capitalUsd,
            leverage = leverage,
            leadAgent = leadAgent,
            book = AppGraph.strategyBook,
            risk = AppGraph.riskGuard,
            requireProven = requireProven
        )
    }
}
