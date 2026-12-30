package com.obdiitools.bluetooth

import kotlinx.coroutines.flow.Flow

interface OBDConnection {
    /** Runs a multi-command adapter operation without allowing interleaving. */
    suspend fun <T> withTransaction(block: suspend OBDConnection.() -> T): T = block(this)

    /** Human-readable transport state, including the last native disconnect reason when available. */
    val transportStatusDescription: String get() = if (isConnected) "connected" else "disconnected"

    val initializationFailureDescription: String? get() = null
    val isConnected: Boolean
    val lastByteReceivedMs: Long
    fun resetActivityTimer()
    suspend fun initialize(): Boolean
    /** Recover an incomplete ELM transaction without tearing down a healthy transport. */
    suspend fun recoverCommandMode(): Boolean = false
    suspend fun query(command: String, timeoutMs: Long = 500): String
    suspend fun queryLines(command: String, timeoutMs: Long = 1000): List<String>
    suspend fun queryUds(ecuAddress: String, did: String): String
    suspend fun pingEcu(address: String): String
    suspend fun queryFreezeFrame(pid: String): String
    suspend fun querySupportedPids(): Set<String>
    fun canMonitorFlow(filter: CanMonitorFilter? = null): Flow<String>
    fun close()
}
