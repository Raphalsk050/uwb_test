package com.example.uwb_test

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import androidx.core.uwb.RangingParameters
import androidx.core.uwb.RangingResult
import androidx.core.uwb.UwbAddress
import androidx.core.uwb.UwbClientSessionScope
import androidx.core.uwb.UwbComplexChannel
import androidx.core.uwb.UwbControllerSessionScope
import androidx.core.uwb.UwbDevice
import androidx.core.uwb.UwbManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.UUID

// ─── Data classes ───
data class RangingData(
    val distanceMeters: Float = 0f,
    val azimuthDegrees: Float = 0f,
    val elevationDegrees: Float = 0f
)

sealed class UwbState {
    data object Idle : UwbState()
    data object NotSupported : UwbState()
    data object Searching : UwbState()
    data class Connecting(val message: String) : UwbState()
    data class Ranging(val data: RangingData) : UwbState()
    data class Error(val message: String) : UwbState()
    data object Disconnected : UwbState()
}

@SuppressLint("MissingPermission")
class UwbRangingManager(private val context: Context) {

    companion object {
        private const val TAG = "UwbRangingManager"
        // Custom service/characteristic UUIDs for OOB exchange
        val SERVICE_UUID: UUID = UUID.fromString("0000FFF0-0000-1000-8000-00805F9B34FB")
        val CHAR_UWB_PARAMS_UUID: UUID = UUID.fromString("0000FFF1-0000-1000-8000-00805F9B34FB")
        // Shared static STS key (8 bytes) — both devices use the same
        val SESSION_KEY = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08)
        const val SESSION_ID = 12345
    }

    private val _state = MutableStateFlow<UwbState>(UwbState.Idle)
    val state: StateFlow<UwbState> = _state.asStateFlow()

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter = bluetoothManager.adapter
    private var gattServer: BluetoothGattServer? = null
    private var gattClient: BluetoothGatt? = null
    private var rangingJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main)

    // UWB session scopes
    private var controllerScope: UwbControllerSessionScope? = null
    private var controleeScope: UwbClientSessionScope? = null

    fun isUwbSupported(): Boolean {
        return context.packageManager.hasSystemFeature("android.hardware.uwb")
    }

    // ════════════════════════════════════════════
    //  CONTROLLER FLOW (advertise + GATT server)
    // ════════════════════════════════════════════
    fun startAsController() {
        if (!isUwbSupported()) { _state.value = UwbState.NotSupported; return }

        rangingJob = scope.launch {
            try {
                _state.value = UwbState.Connecting("Preparando sessão UWB...")

                val uwbManager = UwbManager.createInstance(context)
                val sessionScope = uwbManager.controllerSessionScope()
                controllerScope = sessionScope

                // === DIAGNÓSTICO: Verificar capacidades do dispositivo ===
                logDeviceCapabilities(sessionScope)

                val localAddress = sessionScope.localAddress.address
                val channel = sessionScope.uwbComplexChannel

                Log.d(TAG, "Controller ready. Address: ${localAddress.toHexString()}, Channel: ${channel.channel}, Preamble: ${channel.preambleIndex}")

                // Encode our UWB params: [2 bytes address][4 bytes channel][4 bytes preamble]
                val paramsPayload = ByteBuffer.allocate(10)
                    .put(localAddress)
                    .putInt(channel.channel)
                    .putInt(channel.preambleIndex)
                    .array()

                // Start GATT server to share our params and receive controlee's
                startGattServer(paramsPayload, isController = true)

                // Start BLE advertising
                _state.value = UwbState.Searching
                startAdvertising()

            } catch (e: Exception) {
                Log.e(TAG, "Controller error", e)
                _state.value = UwbState.Error(e.message ?: "Erro ao iniciar controller")
            }
        }
    }

    // ════════════════════════════════════════════
    //  CONTROLEE FLOW (scan + GATT client)
    // ════════════════════════════════════════════
    fun startAsControlee() {
        if (!isUwbSupported()) { _state.value = UwbState.NotSupported; return }

        rangingJob = scope.launch {
            try {
                _state.value = UwbState.Connecting("Preparando sessão UWB...")

                val uwbManager = UwbManager.createInstance(context)
                val sessionScope = uwbManager.clientSessionScope()
                controleeScope = sessionScope

                // === DIAGNÓSTICO: Verificar capacidades do dispositivo ===
                logDeviceCapabilities(sessionScope)

                Log.d(TAG, "Controlee ready. Address: ${sessionScope.localAddress.address.toHexString()}")

                // Start scanning for the controller
                _state.value = UwbState.Searching
                startScanning()

            } catch (e: Exception) {
                Log.e(TAG, "Controlee error", e)
                _state.value = UwbState.Error(e.message ?: "Erro ao iniciar controlee")
            }
        }
    }

    // ════════════════════════════════════════════
    //  BLE ADVERTISING (Controller)
    // ════════════════════════════════════════════
    private fun startAdvertising() {
        val advertiser = bluetoothAdapter.bluetoothLeAdvertiser ?: run {
            _state.value = UwbState.Error("BLE Advertiser não disponível")
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .setIncludeDeviceName(false)
            .build()

        advertiser.startAdvertising(settings, data, object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                Log.d(TAG, "Advertising started")
            }
            override fun onStartFailure(errorCode: Int) {
                Log.e(TAG, "Advertising failed: $errorCode")
                _state.value = UwbState.Error("Falha no BLE advertising: $errorCode")
            }
        })
    }

    // ════════════════════════════════════════════
    //  BLE SCANNING (Controlee)
    // ════════════════════════════════════════════
    private fun startScanning() {
        val scanner = bluetoothAdapter.bluetoothLeScanner ?: run {
            _state.value = UwbState.Error("BLE Scanner não disponível")
            return
        }

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        scanner.startScan(listOf(filter), settings, scanCallback)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            result?.device?.let { device ->
                Log.d(TAG, "Found controller device: ${device.address}")
                bluetoothAdapter.bluetoothLeScanner?.stopScan(this)
                _state.value = UwbState.Connecting("Trocando parâmetros UWB...")
                connectToController(device)
            }
        }
        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "Scan failed: $errorCode")
            _state.value = UwbState.Error("Falha no BLE scan: $errorCode")
        }
    }

    // ════════════════════════════════════════════
    //  GATT SERVER (Controller hosts params)
    // ════════════════════════════════════════════
    private fun startGattServer(localParams: ByteArray, isController: Boolean) {
        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)

        val characteristic = BluetoothGattCharacteristic(
            CHAR_UWB_PARAMS_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        characteristic.value = localParams
        service.addCharacteristic(characteristic)

        gattServer = bluetoothManager.openGattServer(context, object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    Log.d(TAG, "GATT Server: device connected")
                }
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice?, requestId: Int, offset: Int,
                characteristic: BluetoothGattCharacteristic?
            ) {
                Log.d(TAG, "GATT Server: read request")
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, localParams)
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice?, requestId: Int,
                characteristic: BluetoothGattCharacteristic?,
                preparedWrite: Boolean, responseNeeded: Boolean,
                offset: Int, value: ByteArray?
            ) {
                Log.d(TAG, "GATT Server: write request with controlee params")
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
                // Received controlee's UWB address (2 bytes)
                value?.let { controleeParams ->
                    if (controleeParams.size >= 2) {
                        val controleeAddress = controleeParams.copyOfRange(0, 2)
                        // Stop advertising
                        bluetoothAdapter.bluetoothLeAdvertiser?.stopAdvertising(object : AdvertiseCallback() {})
                        // Start UWB ranging as controller
                        startUwbRangingAsController(controleeAddress)
                    }
                }
            }
        })

        gattServer?.addService(service)
    }

    // ════════════════════════════════════════════
    //  GATT CLIENT (Controlee reads controller params, writes own)
    // ════════════════════════════════════════════
    private fun connectToController(device: BluetoothDevice) {
        gattClient = device.connectGatt(context, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    Log.d(TAG, "GATT Client: connected, discovering services")
                    gatt?.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Log.d(TAG, "GATT Client: disconnected")
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    val characteristic = gatt?.getService(SERVICE_UUID)
                        ?.getCharacteristic(CHAR_UWB_PARAMS_UUID)
                    if (characteristic != null) {
                        Log.d(TAG, "GATT Client: reading controller params")
                        gatt.readCharacteristic(characteristic)
                    } else {
                        _state.value = UwbState.Error("Serviço UWB não encontrado no controller")
                    }
                }
            }

            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?, status: Int
            ) {
                if (status == BluetoothGatt.GATT_SUCCESS && characteristic?.value != null) {
                    val data = characteristic.value
                    if (data.size >= 10) {
                        val buf = ByteBuffer.wrap(data)
                        val controllerAddress = ByteArray(2)
                        buf.get(controllerAddress)
                        val channel = buf.getInt()
                        val preambleIndex = buf.getInt()

                        Log.d(TAG, "Got controller params: addr=${controllerAddress.toHexString()}, ch=$channel, pre=$preambleIndex")

                        // Write our address to the controller
                        val controleeAddress = controleeScope?.localAddress?.address ?: return
                        val writeChar = gatt?.getService(SERVICE_UUID)
                            ?.getCharacteristic(CHAR_UWB_PARAMS_UUID)
                        if (writeChar != null) {
                            writeChar.value = controleeAddress
                            gatt.writeCharacteristic(writeChar)
                        }

                        // Start UWB ranging as controlee
                        startUwbRangingAsControlee(controllerAddress, channel, preambleIndex)
                    }
                }
            }
        })
    }

    // ════════════════════════════════════════════
    //  UWB RANGING
    // ════════════════════════════════════════════
    private fun startUwbRangingAsController(controleeAddress: ByteArray) {
        val sessionScope = controllerScope ?: return

        rangingJob = scope.launch {
            try {
                _state.value = UwbState.Connecting("Iniciando UWB ranging...")
                delay(500) // Give BLE time to settle

                val rangingParameters = RangingParameters(
                    uwbConfigType = RangingParameters.CONFIG_UNICAST_DS_TWR,
                    sessionId = SESSION_ID,
                    subSessionId = 0,
                    sessionKeyInfo = SESSION_KEY,
                    subSessionKeyInfo = null,
                    complexChannel = sessionScope.uwbComplexChannel,
                    peerDevices = listOf(UwbDevice(UwbAddress(controleeAddress))),
                    updateRateType = RangingParameters.RANGING_UPDATE_RATE_AUTOMATIC
                )

                collectRangingResults(sessionScope, rangingParameters)
            } catch (e: Exception) {
                Log.e(TAG, "Controller ranging error", e)
                _state.value = UwbState.Error(e.message ?: "Erro no ranging (controller)")
            }
        }
    }

    private fun startUwbRangingAsControlee(
        controllerAddress: ByteArray, channel: Int, preambleIndex: Int
    ) {
        val sessionScope = controleeScope ?: return

        rangingJob = scope.launch {
            try {
                _state.value = UwbState.Connecting("Iniciando UWB ranging...")
                delay(500)

                val rangingParameters = RangingParameters(
                    uwbConfigType = RangingParameters.CONFIG_UNICAST_DS_TWR,
                    sessionId = SESSION_ID,
                    subSessionId = 0,
                    sessionKeyInfo = SESSION_KEY,
                    subSessionKeyInfo = null,
                    complexChannel = UwbComplexChannel(channel, preambleIndex),
                    peerDevices = listOf(UwbDevice(UwbAddress(controllerAddress))),
                    updateRateType = RangingParameters.RANGING_UPDATE_RATE_AUTOMATIC
                )

                collectRangingResults(sessionScope, rangingParameters)
            } catch (e: Exception) {
                Log.e(TAG, "Controlee ranging error", e)
                _state.value = UwbState.Error(e.message ?: "Erro no ranging (controlee)")
            }
        }
    }

    private suspend fun collectRangingResults(
        sessionScope: UwbClientSessionScope, params: RangingParameters
    ) {
        // === DIAGNÓSTICO: Logar configuração usada ===
        Log.d(TAG, "=== RANGING CONFIG ===")
        Log.d(TAG, "  uwbConfigType: ${params.uwbConfigType}")
        Log.d(TAG, "  sessionId: ${params.sessionId}")
        Log.d(TAG, "  updateRateType: ${params.updateRateType}")
        Log.d(TAG, "  complexChannel: ch=${params.complexChannel?.channel}, pre=${params.complexChannel?.preambleIndex}")
        Log.d(TAG, "  peerDevices: ${params.peerDevices.map { it.address.address.toHexString() }}")

        val sessionFlow = sessionScope.prepareSession(params)

        sessionFlow.collect { result ->
            when (result) {
                is RangingResult.RangingResultPosition -> {
                    val pos = result.position
                    // === DIAGNÓSTICO: Logs detalhados de cada campo ===
                    Log.d(TAG, "=== RANGING RESULT ===")
                    Log.d(TAG, "  distance object: ${pos.distance}")
                    Log.d(TAG, "  distance.value: ${pos.distance?.value}")
                    Log.d(TAG, "  azimuth object: ${pos.azimuth}")
                    Log.d(TAG, "  azimuth.value: ${pos.azimuth?.value}")
                    Log.d(TAG, "  elevation object: ${pos.elevation}")
                    Log.d(TAG, "  elevation.value: ${pos.elevation?.value}")

                    if (pos.azimuth == null) {
                        Log.w(TAG, "⚠️ AZIMUTH IS NULL - dispositivo pode não suportar AoA")
                    }
                    if (pos.elevation == null) {
                        Log.w(TAG, "⚠️ ELEVATION IS NULL - dispositivo pode não suportar elevation AoA")
                    }

                    _state.value = UwbState.Ranging(
                        RangingData(
                            distanceMeters = pos.distance?.value ?: 0f,
                            azimuthDegrees = pos.azimuth?.value ?: 0f,
                            elevationDegrees = pos.elevation?.value ?: 0f
                        )
                    )
                }
                is RangingResult.RangingResultPeerDisconnected -> {
                    Log.w(TAG, "Peer disconnected")
                    _state.value = UwbState.Disconnected
                }
                is RangingResult.RangingResultInitialized -> {
                    Log.d(TAG, "✅ Ranging initialized successfully")
                }
                is RangingResult.RangingResultFailure -> {
                    Log.e(TAG, "❌ Ranging failure")
                    _state.value = UwbState.Error("Falha no ranging UWB")
                }
            }
        }
    }

    private fun logDeviceCapabilities(sessionScope: UwbClientSessionScope) {
        try {
            val capabilities = sessionScope.rangingCapabilities
            Log.d(TAG, "══════════════════════════════════════")
            Log.d(TAG, "  UWB DEVICE CAPABILITIES")
            Log.d(TAG, "══════════════════════════════════════")
            Log.d(TAG, "  supportsDistance: ${capabilities.isDistanceSupported}")
            Log.d(TAG, "  supportsAzimuthalAngle: ${capabilities.isAzimuthalAngleSupported}")
            Log.d(TAG, "  supportsElevationAngle: ${capabilities.isElevationAngleSupported}")
            Log.d(TAG, "══════════════════════════════════════")

            if (!capabilities.isAzimuthalAngleSupported) {
                Log.w(TAG, "⚠️ Este dispositivo NÃO suporta azimuth (AoA horizontal)!")
            }
            if (!capabilities.isElevationAngleSupported) {
                Log.w(TAG, "⚠️ Este dispositivo NÃO suporta elevation (AoA vertical)!")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao verificar capabilities: ${e.message}", e)
        }
    }

    fun stop() {
        rangingJob?.cancel()
        rangingJob = null
        gattServer?.close()
        gattServer = null
        gattClient?.close()
        gattClient = null
        try { bluetoothAdapter.bluetoothLeAdvertiser?.stopAdvertising(object : AdvertiseCallback() {}) } catch (_: Exception) {}
        try { bluetoothAdapter.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Exception) {}
        controllerScope = null
        controleeScope = null
        _state.value = UwbState.Idle
    }

    private fun ByteArray.toHexString() = joinToString(":") { String.format("%02X", it) }
}
