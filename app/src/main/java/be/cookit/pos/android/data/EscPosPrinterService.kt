package be.cookit.pos.android.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets

class EscPosPrinterService {
    suspend fun test(
        host: String,
        port: Int
    ): Boolean =
        withContext(
            Dispatchers.IO
        ) {
            if (
                host.isBlank()
            ) {
                return@withContext false
            }

            Socket().use {
                socket ->
                socket.connect(
                    InetSocketAddress(
                        host.trim(),
                        port
                    ),
                    2500
                )

                true
            }
        }

    suspend fun pulseDrawer(
        host: String,
        port: Int
    ): Boolean =
        withContext(
            Dispatchers.IO
        ) {
            if (
                host.isBlank()
            ) {
                return@withContext false
            }

            Socket().use {
                socket ->
                socket.connect(
                    InetSocketAddress(
                        host.trim(),
                        port
                    ),
                    2500
                )

                socket
                    .getOutputStream()
                    .use {
                        out ->
                        /*
                         * ESC p m t1 t2
                         * Drawer kick pulse, drawer pin 2.
                         */
                        out.write(
                            byteArrayOf(
                                0x1B,
                                0x70,
                                0x00,
                                0x19,
                                0xFA.toByte()
                            )
                        )

                        out.flush()
                    }

                true
            }
        }

    /** One printer document, with native QR blocks and a single cut. */
    suspend fun printFiscalBlocks(host: String, port: Int, blocks: List<FiscalPrintBlock>): Boolean =
        withContext(Dispatchers.IO) {
            if (host.isBlank() || blocks.isEmpty()) return@withContext false
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host.trim(),port),2500)
                socket.getOutputStream().use { out ->
                    out.write(byteArrayOf(0x1B,0x40))
                    for (block in blocks) {
                        when (block.type) {
                            "text" -> out.write(block.value.toByteArray(StandardCharsets.UTF_8))
                            "qr" -> {
                                val data=block.value.toByteArray(StandardCharsets.UTF_8)
                                require(data.isNotEmpty() && data.size <= 2953) { "Fiscal QR data exceeds printer capacity" }
                                val length=data.size+3
                                out.write(byteArrayOf(0x0A,0x1D,0x28,0x6B,0x04,0x00,0x31,0x41,0x32,0x00))
                                out.write(byteArrayOf(0x1D,0x28,0x6B,0x03,0x00,0x31,0x43,0x04))
                                out.write(byteArrayOf(0x1D,0x28,0x6B,0x03,0x00,0x31,0x45,0x31))
                                out.write(byteArrayOf(0x1D,0x28,0x6B,(length and 0xFF).toByte(),(length shr 8).toByte(),0x31,0x50,0x30))
                                out.write(data)
                                out.write(byteArrayOf(0x1D,0x28,0x6B,0x03,0x00,0x31,0x51,0x30,0x0A))
                            }
                            else -> error("Unsupported fiscal print block")
                        }
                    }
                    out.write(byteArrayOf(0x1B,0x64,0x03,0x1D,0x56,0x42,0x00))
                    out.flush()
                }
                true
            }
        }

    suspend fun printText(
        host: String,
        port: Int,
        text: String,
        cut: Boolean = true
    ): Boolean =
        withContext(
            Dispatchers.IO
        ) {
            if (
                host.isBlank()
                || text.isBlank()
            ) {
                return@withContext false
            }

            Socket().use {
                socket ->
                socket.connect(
                    InetSocketAddress(
                        host.trim(),
                        port
                    ),
                    2500
                )

                socket
                    .getOutputStream()
                    .use {
                        out ->

                        /*
                         * ESC @ — initialize printer.
                         */
                        out.write(
                            byteArrayOf(
                                0x1B,
                                0x40
                            )
                        )

                        out.write(
                            text
                                .trimEnd()
                                .plus(
                                    "\n\n"
                                )
                                .toByteArray(
                                    StandardCharsets.UTF_8
                                )
                        )

                        /*
                         * Feed before cut.
                         */
                        out.write(
                            byteArrayOf(
                                0x1B,
                                0x64,
                                0x03
                            )
                        )

                        if (
                            cut
                        ) {
                            /*
                             * GS V 66 0 — partial cut.
                             */
                            out.write(
                                byteArrayOf(
                                    0x1D,
                                    0x56,
                                    0x42,
                                    0x00
                                )
                            )
                        }

                        out.flush()
                    }

                true
            }
        }
}
