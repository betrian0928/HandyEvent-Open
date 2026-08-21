package com.example.handyevent

import android.hardware.usb.UsbDeviceConnection
import java.util.concurrent.ConcurrentHashMap

/**
 * Hardware-specific camera control boundary.
 *
 * The open-source core deliberately does not bundle vendor initialization or register
 * transports. An adapter may be supplied by a camera vendor, a separately licensed module,
 * or an implementation based entirely on public documentation.
 */
interface CameraControlAdapter : AutoCloseable {
    /** Returns null on success, otherwise a user-facing error. */
    fun initialize(): String?

    fun writeRegister(address: Int, value: Int): Boolean = false

    fun readRegisterRaw(address: Int): ByteArray? = null

    override fun close() = Unit
}

fun interface CameraControlAdapterFactory {
    fun create(
        connection: UsbDeviceConnection,
        endpoints: DeviceEndpoints
    ): CameraControlAdapter
}

/** Process-local registry. Register adapters before the first USB device scan. */
object CameraAdapterRegistry {
    private val factories = ConcurrentHashMap<BoardTransport, CameraControlAdapterFactory>()

    fun register(transport: BoardTransport, factory: CameraControlAdapterFactory) {
        require(transport != BoardTransport.UNKNOWN) { "UNKNOWN cannot have a control adapter" }
        factories[transport] = factory
    }

    fun unregister(transport: BoardTransport) {
        factories.remove(transport)
    }

    fun hasFactory(transport: BoardTransport): Boolean = factories.containsKey(transport)

    internal fun create(
        transport: BoardTransport,
        connection: UsbDeviceConnection,
        endpoints: DeviceEndpoints
    ): CameraControlAdapter? = factories[transport]?.create(connection, endpoints)
}
