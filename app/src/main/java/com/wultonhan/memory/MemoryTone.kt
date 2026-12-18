package com.wultonhan.memory

/** Column order is shared by the glass, shelf lighting and the colour picker. */
enum class MemoryTone(val title: String, val argb: Int) {
    CORAL("红色", 0xffff5b4c.toInt()),
    AMBER("橙色", 0xffffa83e.toInt()),
    HONEY("黄色", 0xffffdf55.toInt()),
    JADE("绿色", 0xff5be48b.toInt()),
    LAGOON("青色", 0xff41e1da.toInt()),
    AZURE("蓝色", 0xff509dff.toInt()),
    IRIS("紫色", 0xffae86ff.toInt()),
    ROSE("粉色", 0xffff79b0.toInt());

    companion object {
        val CLEAR = 0xffe2edf3.toInt()
    }
}
