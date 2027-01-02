package com.example.myapp.modbridge

import com.tinker.modbridge.sdk.TinkerModBridgeProvider

/**
 * Contoh minimal provider Modbridge untuk app milik sendiri.
 *
 * Manifest app target:
 *
 *   <uses-permission android:name="com.tinker.permission.MODBRIDGE"/>
 *
 *   <provider
 *       android:name=".modbridge.MyModbridgeProvider"
 *       android:authorities="${applicationId}.tinker.modbridge"
 *       android:exported="true"
 *       android:permission="com.tinker.permission.MODBRIDGE"/>
 *
 *   <meta-data
 *       android:name="com.tinker.modbridge.schema"
 *       android:value='{"v":1,"name":"MyApp","toggles":[
 *         {"id":"debug_log","type":"bool","label":"Verbose log","default":false},
 *         {"id":"fps_cap","type":"int","label":"FPS cap","min":30,"max":120,"default":60},
 *         {"id":"speed","type":"float","label":"Speed x","min":0.5,"max":3.0,"default":1.0},
 *         {"id":"mode","type":"enum","label":"Mode","values":["normal","debug","bench"],"default":"normal"}
 *       ]}'/>
 *
 * Cukup satu baris class: schema, validasi, SharedPreferences, dan notifyChange
 * sudah ditangani base class TinkerModBridgeProvider (lihat TinkerModBridge.kt).
 */
class MyModbridgeProvider : TinkerModBridgeProvider()
