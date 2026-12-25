package org.evensteven.phone.rcseam

// #1093-remote-removal seam shim (lab builds): every consumer of the debug
// event stream / remote-control indicator model resolves these neutral
// symbols, which typealias straight onto the real feature-api classes in
// org.evensteven.remotecontrol. Bytecode is unchanged (typealiases are
// compile-time); the Play variant compiles the no-op replacements in
// src/remoteControlStub instead, so the Play dex carries no
// org/evensteven/remotecontrol class at all.
typealias EvenStevenEvent = org.evensteven.remotecontrol.EvenStevenEvent
typealias EvenStevenEventDispatcher = org.evensteven.remotecontrol.EvenStevenEventDispatcher
typealias EvenStevenEventJson = org.evensteven.remotecontrol.EvenStevenEventJson
typealias EvenStevenEventRingBuffer = org.evensteven.remotecontrol.EvenStevenEventRingBuffer
typealias EvenStevenEventSanitizer = org.evensteven.remotecontrol.EvenStevenEventSanitizer
typealias EvenStevenEventSink = org.evensteven.remotecontrol.EvenStevenEventSink
typealias EvenStevenNoOpEventSink = org.evensteven.remotecontrol.EvenStevenNoOpEventSink
typealias EvenStevenFrameSignal = org.evensteven.remotecontrol.EvenStevenFrameSignal
typealias EvenStevenFrameStream = org.evensteven.remotecontrol.EvenStevenFrameStream
typealias EvenStevenFrameWatchdog = org.evensteven.remotecontrol.EvenStevenFrameWatchdog
typealias EvenStevenTextDeduper = org.evensteven.remotecontrol.EvenStevenTextDeduper
typealias RcIndicatorState = org.evensteven.remotecontrol.RemoteControlSessionIndicatorState
// Nested classifiers are not reachable through a typealias, so the seam exposes
// plain aliases for the nested types consumers reference (bytecode unchanged).
typealias EvenStevenCaption = org.evensteven.remotecontrol.EvenStevenEvent.Caption
typealias EvenStevenStats = org.evensteven.remotecontrol.EvenStevenEvent.Stats
typealias EvenStevenPress = org.evensteven.remotecontrol.EvenStevenEvent.Press
typealias EvenStevenEventPage = org.evensteven.remotecontrol.EvenStevenEventRingBuffer.EventPage
typealias EvenStevenFirstFrame = org.evensteven.remotecontrol.EvenStevenFrameSignal.FirstFrame
typealias EvenStevenNoFrame = org.evensteven.remotecontrol.EvenStevenFrameSignal.NoFrame
typealias EvenStevenRunningAgain = org.evensteven.remotecontrol.EvenStevenFrameSignal.RunningAgain
typealias EvenStevenFpsSignal = org.evensteven.remotecontrol.EvenStevenFrameSignal.Fps
