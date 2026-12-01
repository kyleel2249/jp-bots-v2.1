package com.scalper.bot.strategy

import com.scalper.bot.data.Kline

/** Column-oriented OHLCV candles, oldest first. */
class Series(
    val t: LongArray,
    val o: DoubleArray,
    val h: DoubleArray,
    val l: DoubleArray,
    val c: DoubleArray,
    val v: DoubleArray
) {
    val size: Int get() = c.size

    companion object {
        fun from(k: List<Kline>): Series = Series(
            LongArray(k.size) { k[it].t },
            DoubleArray(k.size) { k[it].o },
            DoubleArray(k.size) { k[it].h },
            DoubleArray(k.size) { k[it].l },
            DoubleArray(k.size) { k[it].c },
            DoubleArray(k.size) { k[it].v }
        )
    }
}
