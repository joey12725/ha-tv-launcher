package org.hatvlauncher.media

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec

/**
 * Presents several HTTP files as one contiguous stream. Home Assistant caps uploads at 10 MB,
 * so tv_media.py uploads big files as consecutive byte slices; this stitches them back together
 * (with seeking) without writing anything to disk.
 */
@OptIn(UnstableApi::class)
class PartsDataSource(
    private val upstreamFactory: DataSource.Factory,
    private val urls: List<String>,
    private val sizes: List<Long>,
) : BaseDataSource(true) {
    private val total = sizes.sum()
    private var upstream: DataSource? = null
    private var part = 0
    private var remaining = 0L
    private var uri: Uri? = null

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        var pos = dataSpec.position
        part = 0
        while (part < sizes.size && pos >= sizes[part]) { pos -= sizes[part]; part++ }
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else total - dataSpec.position
        openPart(pos)
        transferStarted(dataSpec)
        return remaining
    }

    private fun openPart(offset: Long) {
        upstream?.close()
        upstream = null
        if (part >= urls.size) return
        val ds = upstreamFactory.createDataSource()
        ds.open(DataSpec.Builder().setUri(urls[part]).setPosition(offset).build())
        upstream = ds
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        while (true) {
            val ds = upstream ?: return C.RESULT_END_OF_INPUT
            val n = ds.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
            if (n == C.RESULT_END_OF_INPUT) {
                part++
                openPart(0)
                continue
            }
            remaining -= n
            bytesTransferred(n)
            return n
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        try { upstream?.close() } finally {
            upstream = null
            if (uri != null) { uri = null; transferEnded() }
        }
    }

    class Factory(private val upstream: DataSource.Factory, private val urls: List<String>, private val sizes: List<Long>) :
        DataSource.Factory {
        override fun createDataSource(): DataSource = PartsDataSource(upstream, urls, sizes)
    }
}
