package com.techbao.controlphone.cursor

/*
 * 兼容层：还原源码在 ControlAccessibilityService / PhoneControlManager 里以
 * com.techbao.controlphone.cursor.* 的名义引用光标数据包，而数据包的实际定义
 * 在 Protocol.kt（com.techbao.controlphone 包）。这里用 typealias 把两个名字
 * 接起来，保持原文件 import 不变。
 */

typealias CursorMotionPacket = com.techbao.controlphone.CursorMotionPacket

typealias CursorSwipePacket = com.techbao.controlphone.CursorSwipePacket

typealias PhoneCursorModeMessage = com.techbao.controlphone.PhoneCursorModeMessage
