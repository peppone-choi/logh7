package org.logh7.gateway

import io.netty.buffer.Unpooled
import io.netty.channel.ChannelFutureListener
import io.netty.channel.ChannelHandlerContext

/** evidence:guess — event-loop-only completion; IO success is not peer acceptance. */
internal object SecureWriter {
    /** A peer that stops reading keeps at most this much encrypted output in the server; the single last batch may pass it. */
    const val MAX_UNSENT_BYTES = 4L * 1024 * 1024
    /** True when [ctx]'s peer reads too slowly for another batch: too many bytes or too many batches are still unsent. */
    fun overflowed(ctx: ChannelHandlerContext, exchange: GameExchange) = ctx.channel().isActive &&
        (ctx.channel().bytesBeforeWritable() > MAX_UNSENT_BYTES || exchange.pendingBatches >= Handshake.MAX_PENDING_BATCHES)
    fun write(ctx: ChannelHandlerContext, exchange: GameExchange, batch: OutboundBatch) {
        fun terminate() {
            try { exchange.close() } finally { ctx.close() }
        }
        if (!ctx.channel().isActive || exchange.state == GameExchange.State.CLOSED) { terminate(); return }
        if (ctx.channel().bytesBeforeWritable() > MAX_UNSENT_BYTES) { exchange.countOverflow(); terminate(); return }
        val rejected = exchange.state == GameExchange.State.REJECTED
        try {
            exchange.submitting(batch)
            ctx.writeAndFlush(Unpooled.wrappedBuffer(batch.bytes)).addListener(ChannelFutureListener { result ->
                if (!result.isSuccess) terminate()
                else {
                    try { exchange.committed(batch) } catch (_: Exception) { terminate(); return@ChannelFutureListener }
                    if (rejected) terminate()
                }
            })
        } catch (_: Exception) { terminate() }
    }
}
