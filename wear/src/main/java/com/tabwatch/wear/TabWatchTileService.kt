package com.tabwatch.wear

import android.content.Context
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.DimensionBuilders.wrap
import androidx.wear.protolayout.LayoutElementBuilders.*
import androidx.wear.protolayout.ModifiersBuilders.*
import androidx.wear.protolayout.ResourceBuilders.Resources
import androidx.wear.protolayout.TimelineBuilders.Timeline
import androidx.wear.protolayout.TimelineBuilders.TimelineEntry
import androidx.wear.tiles.RequestBuilders.ResourcesRequest
import androidx.wear.tiles.RequestBuilders.TileRequest
import androidx.wear.tiles.TileBuilders.Tile
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

private class ImmediateFuture<T>(private val value: T) : ListenableFuture<T> {
    override fun addListener(listener: Runnable, executor: Executor) = executor.execute(listener)
    override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
    override fun isCancelled(): Boolean = false
    override fun isDone(): Boolean = true
    override fun get(): T = value
    override fun get(timeout: Long, unit: TimeUnit?): T = value
}

class TabWatchTileService : TileService() {

    companion object {
        fun requestUpdate(context: Context) {
            runCatching {
                getUpdater(context).requestUpdate(TabWatchTileService::class.java)
            }
        }
    }

    override fun onTileRequest(requestParams: TileRequest): ListenableFuture<Tile> {
        val connected = WatchRepository.connected.value
        val st = WatchRepository.tabletState.value
        val entry = TimelineEntry.Builder()
            .setLayout(Layout.Builder().setRoot(buildLayout(this, connected, st.batteryLevel, st.batteryTempC, st.mediaTitle)).build())
            .build()
        val tile = Tile.Builder()
            .setResourcesVersion("1")
            .setTileTimeline(Timeline.Builder().addTimelineEntry(entry).build())
            .setFreshnessIntervalMillis(20_000)
            .build()
        return ImmediateFuture(tile)
    }

    override fun onTileResourcesRequest(requestParams: ResourcesRequest): ListenableFuture<Resources> {
        return ImmediateFuture(Resources.Builder().setVersion("1").build())
    }

    private fun buildLayout(
        context: Context,
        connected: Boolean,
        battery: Int,
        tempC: Float,
        mediaTitle: String
    ): LayoutElement {
        val click = Clickable.Builder()
            .setOnClick(
                ActionBuilders.LaunchAction.Builder()
                    .setAndroidActivity(
                        ActionBuilders.AndroidActivity.Builder()
                            .setPackageName(context.packageName)
                            .setClassName("${context.packageName}.MainActivity")
                            .build()
                    ).build()
            ).build()

        val col = Column.Builder()
            .setWidth(wrap())
            .setHeight(wrap())
            .setHorizontalAlignment(HORIZONTAL_ALIGN_CENTER)
            .setModifiers(Modifiers.Builder().setClickable(click).build())

        col.addContent(
            Text.Builder()
                .setText(if (connected) "📡 TAB S10 LITE BAĞLI" else "⏳ TAB S10 LITE")
                .setFontStyle(
                    FontStyle.Builder()
                        .setSize(sp(11f))
                        .setColor(argb(if (connected) 0xFF34D399.toInt() else 0xFFFBBF24.toInt()))
                        .build()
                )
                .build()
        )
        col.addContent(Spacer.Builder().setHeight(dp(4f)).build())
        col.addContent(
            Text.Builder()
                .setText("🔋 %$battery • ${tempC}°C")
                .setFontStyle(
                    FontStyle.Builder()
                        .setSize(sp(20f))
                        .setWeight(FONT_WEIGHT_BOLD)
                        .setColor(argb(0xFFFFFFFF.toInt()))
                        .build()
                )
                .build()
        )
        col.addContent(Spacer.Builder().setHeight(dp(4f)).build())
        col.addContent(
            Text.Builder()
                .setText(if (mediaTitle.isNotBlank()) "🎵 ${mediaTitle.take(20)}" else "Kontrol için dokun")
                .setFontStyle(FontStyle.Builder().setSize(sp(11f)).setColor(argb(0xFF94A3B8.toInt())).build())
                .build()
        )

        return Box.Builder()
            .setWidth(expand())
            .setHeight(expand())
            .setHorizontalAlignment(HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(VERTICAL_ALIGN_CENTER)
            .addContent(col.build())
            .build()
    }
}
