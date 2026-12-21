package io.github.daoheyan.btyport

import org.junit.Assert.*
import org.junit.Test

class HidDescriptorParserTest {
    private enum class ReportKind { INPUT, OUTPUT, FEATURE }

    private data class MainField(
        val kind: ReportKind,
        val reportId: Int,
        val usagePage: Int,
        val usages: List<Int>,
        val usageMin: Int?,
        val usageMax: Int?,
        val logicalMin: Int,
        val logicalMax: Int,
        val reportSize: Int,
        val reportCount: Int,
        val flags: Int,
    ) {
        val totalBits: Int get() = reportSize * reportCount
    }

    private data class GlobalState(
        var usagePage: Int = 0,
        var logicalMin: Int = 0,
        var logicalMax: Int = 0,
        var physicalMin: Int = 0,
        var physicalMax: Int = 0,
        var unitExponent: Int = 0,
        var unit: Int = 0,
        var reportSize: Int = 0,
        var reportId: Int = 0,
        var reportCount: Int = 0,
    )

    private data class ParsedDescriptor(
        val fields: List<MainField>,
        val finalDepth: Int,
    ) {
        fun bitsFor(kind: ReportKind, reportId: Int): Int =
            fields.filter { it.kind == kind && it.reportId == reportId }.sumOf { it.totalBits }
    }

    private fun parseHidDescriptor(bytes: ByteArray): ParsedDescriptor {
        val globalStack = ArrayDeque<GlobalState>()
        var global = GlobalState()
        val usages = mutableListOf<Int>()
        var usageMin: Int? = null
        var usageMax: Int? = null
        var depth = 0
        val fields = mutableListOf<MainField>()

        fun readUnsigned(offset: Int, size: Int): Int {
            var v = 0
            for (i in 0 until size) {
                v = v or ((bytes[offset + i].toInt() and 0xFF) shl (8 * i))
            }
            return v
        }

        fun readSigned(offset: Int, size: Int): Int {
            if (size == 0) return 0
            val raw = readUnsigned(offset, size)
            val signBit = 1 shl (size * 8 - 1)
            return if ((raw and signBit) != 0) raw - (1 shl (size * 8)) else raw
        }

        var pos = 0
        while (pos < bytes.size) {
            val prefix = bytes[pos++].toInt() and 0xFF
            assertNotEquals("Long items are unexpected in descriptors", 0xFE, prefix)
            val sizeCode = prefix and 0x03
            val size = if (sizeCode == 3) 4 else sizeCode
            val type = (prefix ushr 2) and 0x03
            val tag = (prefix ushr 4) and 0x0F
            assertTrue("Truncated HID item at offset ${pos - 1}", pos + size <= bytes.size)

            when (type) {
                0 -> { // Main
                    when (tag) {
                        0x8, 0x9, 0xB -> {
                            val kind = when (tag) {
                                0x8 -> ReportKind.INPUT
                                0x9 -> ReportKind.OUTPUT
                                else -> ReportKind.FEATURE
                            }
                            fields += MainField(
                                kind = kind,
                                reportId = global.reportId,
                                usagePage = global.usagePage,
                                usages = usages.toList(),
                                usageMin = usageMin,
                                usageMax = usageMax,
                                logicalMin = global.logicalMin,
                                logicalMax = global.logicalMax,
                                reportSize = global.reportSize,
                                reportCount = global.reportCount,
                                flags = readUnsigned(pos, size),
                            )
                        }
                        0xA -> depth++
                        0xC -> {
                            depth--
                            assertTrue("Unmatched End Collection at offset ${pos - 1}", depth >= 0)
                        }
                        else -> fail("Unknown Main tag 0x${tag.toString(16)}")
                    }
                    // Local items are cleared after every Main item per HID 1.11 section 6.2.2.8.
                    usages.clear()
                    usageMin = null
                    usageMax = null
                }
                1 -> { // Global
                    when (tag) {
                        0x0 -> global.usagePage = readUnsigned(pos, size)
                        0x1 -> global.logicalMin = readSigned(pos, size)
                        0x2 -> global.logicalMax = readSigned(pos, size)
                        0x3 -> global.physicalMin = readSigned(pos, size)
                        0x4 -> global.physicalMax = readSigned(pos, size)
                        0x5 -> global.unitExponent = readSigned(pos, size)
                        0x6 -> global.unit = readUnsigned(pos, size)
                        0x7 -> global.reportSize = readUnsigned(pos, size)
                        0x8 -> global.reportId = readUnsigned(pos, size)
                        0x9 -> global.reportCount = readUnsigned(pos, size)
                        0xA -> globalStack.addLast(global.copy())
                        0xB -> {
                            assertTrue("Pop with empty global stack", globalStack.isNotEmpty())
                            global = globalStack.removeLast()
                        }
                        else -> fail("Unknown Global tag 0x${tag.toString(16)}")
                    }
                }
                2 -> { // Local
                    when (tag) {
                        0x0 -> usages += readUnsigned(pos, size)
                        0x1 -> usageMin = readUnsigned(pos, size)
                        0x2 -> usageMax = readUnsigned(pos, size)
                        else -> Unit
                    }
                }
                else -> fail("Reserved HID item type $type")
            }
            pos += size
        }

        assertEquals("Descriptor did not consume exact byte length", bytes.size, pos)
        assertEquals("HID collections must be balanced", 0, depth)
        return ParsedDescriptor(fields, depth)
    }

    @Test fun keyboardPtpFitsSdpLimitAndAssignsDigitizerUsagePageToFeatures() {
        val desc = DescriptorCollection.KEYBOARD_PTP
        assertTrue("KEYBOARD_PTP size ${desc.size} must fit SDP limit <= 247", desc.size <= 247)

        val parsed = parseHidDescriptor(desc)
        assertEquals(0, parsed.finalDepth)

        assertEquals(64, parsed.bitsFor(ReportKind.INPUT, DescriptorCollection.KEYBOARD_ID.toInt()))
        assertEquals(
            DescriptorCollection.PTP_REPORT_LEN * 8,
            parsed.bitsFor(ReportKind.INPUT, DescriptorCollection.TOUCHPAD_ID.toInt()),
        )

        val contactMax = parsed.fields.single {
            it.kind == ReportKind.FEATURE && it.reportId == DescriptorCollection.FEATURE_CONTACT_MAX_ID.toInt()
        }
        assertEquals(0x0D, contactMax.usagePage)
        assertEquals(listOf(0x55), contactMax.usages)
        assertEquals(0, contactMax.logicalMin)
        assertEquals(127, contactMax.logicalMax)
        assertEquals(8, contactMax.totalBits)

        val inputMode = parsed.fields.single {
            it.kind == ReportKind.FEATURE && it.reportId == DescriptorCollection.FEATURE_INPUT_MODE_ID.toInt()
        }
        assertEquals(0x0D, inputMode.usagePage)
        assertEquals(listOf(0x52), inputMode.usages)
        assertEquals(0, inputMode.logicalMin)
        assertEquals(10, inputMode.logicalMax)
        assertEquals(8, inputMode.totalBits)
    }

    @Test fun mouseKeyboardComboParsesCleanlyWithExpectedReportSizes() {
        val parsed = parseHidDescriptor(DescriptorCollection.MOUSE_KEYBOARD_COMBO)
        assertEquals(0, parsed.finalDepth)
        assertEquals(64, parsed.bitsFor(ReportKind.INPUT, DescriptorCollection.KEYBOARD_ID.toInt()))
        assertEquals(8, parsed.bitsFor(ReportKind.OUTPUT, DescriptorCollection.KEYBOARD_ID.toInt()))
        assertEquals(16, parsed.bitsFor(ReportKind.INPUT, DescriptorCollection.CONSUMER_ID.toInt()))
        assertEquals(32, parsed.bitsFor(ReportKind.INPUT, DescriptorCollection.MOUSE_ID.toInt()))
    }
}
