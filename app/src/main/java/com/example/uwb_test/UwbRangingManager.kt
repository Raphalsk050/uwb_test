package com.example.uwb_test

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.UUID

// ─── Data classes ───
data class RangingData(
    val distanceMeters: Float = 0f,
    val azimuthDegrees: Float = 0f,
    val elevationDegrees: Float = 0f,
    val isDirectionEstimated: Boolean = false,
    val directionConfidence: Float = 0f,
    val myHeading: Float = 0f,
    val remoteHeading: Float = 0f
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
        val SERVICE_UUID: UUID = UUID.fromString("0000FFF0-0000-1000-8000-00805F9B34FB")
        val CHAR_UWB_PARAMS_UUID: UUID = UUID.fromString("0000FFF1-0000-1000-8000-00805F9B34FB")
        val CHAR_HEADING_UUID: UUID = UUID.fromString("0000FFF2-0000-1000-8000-00805F9B34FB")
        val CCC_DESCRIPTOR_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
        val SESSION_KEY = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08)
        const val SESSION_ID = 12345
        private const val RSSI_HISTORY_SIZE = 36  // 360° / 10° bins
        private const val HEADING_SEND_INTERVAL_MS = 250L
    }

    private val _state = MutableStateFlow<UwbState>(UwbState.Idle)
    val state: StateFlow<UwbState> = _state.asStateFlow()

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter = bluetoothManager.adapter
    private var gattServer: BluetoothGattServer? = null
    private var gattClient: BluetoothGatt? = null
    private var rangingJob: Job? = null
    private var headingJob: Job? = null
    private var rssiJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main)

    // UWB session scopes
    private var controllerScope: UwbControllerSessionScope? = null
    private var controleeScope: UwbClientSessionScope? = null

    // Orientation & direction estimation
    val orientationManager = DeviceOrientationManager(context)
    private var remoteHeading: Float = 0f
    private var hasRemoteHeading = false
    private var connectedDevice: BluetoothDevice? = null

    // RSSI-based direction tracking
    private val rssiByHeadingBin = FloatArray(RSSI_HISTORY_SIZE) { -100f }
    private var rssiSampleCount = 0
    private var bestRssiHeading: Float = 0f
    private var directionConfidence: Float = 0f

    // Current UWB distance
    private var currentDistance: Float = 0f

    // Track if UWB provides native AoA
    private var hasNativeAoA = false

    fun isUwbSupported(): Boolean {
        return context.packageManager.hasSystemFeature("android.hardware.uwb")
    }

    // ════════════════════════════════════════════
    //  CONTROLLER FLOW
    // ════════════════════════════════════════════
    fun startAsController() {
        if (!isUwbSupported()) { _state.value = UwbState.NotSupported; return }

        orientationManager.start()

        rangingJob = scope.launch {
            try {
                _state.value = UwbState.Connecting("Preparando sessão UWB...")

                val uwbManager = UwbManager.createInstance(context)
                val sessionScope = uwbManager.controllerSessionScope()
                controllerScope = sessionScope

                // Check if native AoA is supported
                try {
                    val caps = sessionScope.rangingCapabilities
                    hasNativeAoA = caps.isAzimuthalAngleSupported
                    Log.d(TAG, "Native AoA supported: $hasNativeAoA")
                } catch (_: Exception) {}

                val localAddress = sessionScope.localAddress.address
                val channel = sessionScope.uwbComplexChannel

                Log.d(TAG, "Controller ready. Address: ${localAddress.toHexString()}, Channel: ${channel.channel}, Preamble: ${channel.preambleIndex}")

                val paramsPayload = ByteBuffer.allocate(10)
                    .put(localAddress)
                    .putInt(channel.channel)
                    .putInt(channel.preambleIndex)
                    .array()

                startGattServer(paramsPayload)
                _state.value = UwbState.Searching
                startAdvertising()

            } catch (e: Exception) {
                Log.e(TAG, "Controller error", e)
                _state.value = UwbState.Error(e.message ?: "Erro ao iniciar controller")
            }
        }
    }

    // ════════════════════════════════════════════
    //  CONTROLEE FLOW
    // ════════════════════════════════════════════
    fun startAsControlee() {
        if (!isUwbSupported()) { _state.value = UwbState.NotSupported; return }

        orientationManager.start()

        rangingJob = scope.launch {
            try {
                _state.value = UwbState.Connecting("Preparando sessão UWB...")

                val uwbManager = UwbManager.createInstance(context)
                val sessionScope = uwbManager.clientSessionScope()
                controleeScope = sessionScope

                try {
                    val caps = sessionScope.rangingCapabilities
                    hasNativeAoA = caps.isAzimuthalAngleSupported
                    Log.d(TAG, "Native AoA supported: $hasNativeAoA")
                } catch (_: Exception) {}

                Log.d(TAG, "Controlee ready. Address: ${sessionScope.localAddress.address.toHexString()}")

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
    //  GATT SERVER (Controller)
    //  - FFF1: UWB params (read/write)
    //  - FFF2: Heading exchange (notify + write)
    // ════════════════════════════════════════════
    private fun startGattServer(localParams: ByteArray) {
        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)

        // UWB params characteristic
        val uwbChar = BluetoothGattCharacteristic(
            CHAR_UWB_PARAMS_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        uwbChar.value = localParams
        service.addCharacteristic(uwbChar)

        // Heading exchange characteristic (notify controller heading, controlee writes its heading)
        val headingChar = BluetoothGattCharacteristic(
            CHAR_HEADING_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                    BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        // CCC descriptor for notifications
        val cccDescriptor = BluetoothGattDescriptor(
            CCC_DESCRIPTOR_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        )
        cccDescriptor.value = BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
        headingChar.addDescriptor(cccDescriptor)
        service.addCharacteristic(headingChar)

        gattServer = bluetoothManager.openGattServer(context, object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    Log.d(TAG, "GATT Server: device connected")
                    connectedDevice = device
                }
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice?, requestId: Int, offset: Int,
                characteristic: BluetoothGattCharacteristic?
            ) {
                when (characteristic?.uuid) {
                    CHAR_UWB_PARAMS_UUID -> {
                        Log.d(TAG, "GATT Server: UWB params read request")
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, localParams)
                    }
                    CHAR_HEADING_UUID -> {
                        val headingBytes = ByteBuffer.allocate(4).putFloat(orientationManager.heading.value).array()
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, headingBytes)
                    }
                    else -> {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    }
                }
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice?, requestId: Int,
                characteristic: BluetoothGattCharacteristic?,
                preparedWrite: Boolean, responseNeeded: Boolean,
                offset: Int, value: ByteArray?
            ) {
                when (characteristic?.uuid) {
                    CHAR_UWB_PARAMS_UUID -> {
                        Log.d(TAG, "GATT Server: write request with controlee params")
                        if (responseNeeded) {
                            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                        }
                        value?.let { controleeParams ->
                            if (controleeParams.size >= 2) {
                                val controleeAddress = controleeParams.copyOfRange(0, 2)
                                bluetoothAdapter.bluetoothLeAdvertiser?.stopAdvertising(object : AdvertiseCallback() {})
                                startUwbRangingAsController(controleeAddress)
                                // Start heading notifications to controlee
                                startHeadingNotifications(device)
                            }
                        }
                    }
                    CHAR_HEADING_UUID -> {
                        // Controlee wrote its heading
                        if (responseNeeded) {
                            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                        }
                        value?.let { headingBytes ->
                            if (headingBytes.size >= 4) {
                                remoteHeading = ByteBuffer.wrap(headingBytes).getFloat()
                                hasRemoteHeading = true
                            }
                        }
                    }
                }
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice?, requestId: Int,
                descriptor: BluetoothGattDescriptor?,
                preparedWrite: Boolean, responseNeeded: Boolean,
                offset: Int, value: ByteArray?
            ) {
                if (descriptor?.uuid == CCC_DESCRIPTOR_UUID) {
                    Log.d(TAG, "GATT Server: CCC descriptor written (notifications toggled)")
                    if (responseNeeded) {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                    }
                }
            }
        })

        gattServer?.addService(service)
    }

    // ════════════════════════════════════════════
    //  HEADING NOTIFICATIONS (Controller → Controlee)
    // ════════════════════════════════════════════
    private fun startHeadingNotifications(device: BluetoothDevice?) {
        headingJob?.cancel()
        headingJob = scope.launch {
            while (isActive) {
                device?.let { dev ->
                    val headingChar = gattServer?.getService(SERVICE_UUID)
                        ?.getCharacteristic(CHAR_HEADING_UUID)
                    if (headingChar != null) {
                        val heading = orientationManager.heading.value
                        headingChar.value = ByteBuffer.allocate(4).putFloat(heading).array()
                        try {
                            gattServer?.notifyCharacteristicChanged(dev, headingChar, false)
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to notify heading: ${e.message}")
                        }
                    }
                }
                delay(HEADING_SEND_INTERVAL_MS)
            }
        }
    }

    // ════════════════════════════════════════════
    //  GATT CLIENT (Controlee)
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

                        // Subscribe to heading notifications
                        subscribeToHeadingNotifications(gatt)

                        // Start UWB ranging
                        startUwbRangingAsControlee(controllerAddress, channel, preambleIndex)
                    }
                }
            }

            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?
            ) {
                if (characteristic?.uuid == CHAR_HEADING_UUID) {
                    characteristic.value?.let { headingBytes ->
                        if (headingBytes.size >= 4) {
                            remoteHeading = ByteBuffer.wrap(headingBytes).getFloat()
                            hasRemoteHeading = true
                        }
                    }
                }
            }

            override fun onReadRemoteRssi(gatt: BluetoothGatt?, rssi: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    updateRssiMap(rssi)
                }
            }
        })
    }

    @Suppress("DEPRECATION")
    private fun subscribeToHeadingNotifications(gatt: BluetoothGatt?) {
        val headingChar = gatt?.getService(SERVICE_UUID)
            ?.getCharacteristic(CHAR_HEADING_UUID) ?: return

        gatt.setCharacteristicNotification(headingChar, true)
        val descriptor = headingChar.getDescriptor(CCC_DESCRIPTOR_UUID)
        if (descriptor != null) {
            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            gatt.writeDescriptor(descriptor)
            Log.d(TAG, "Subscribed to heading notifications")
        }

        // Start sending our heading to controller periodically
        startControleeHeadingSender(gatt)

        // Start RSSI reading
        startRssiTracking(gatt)
    }

    private fun startControleeHeadingSender(gatt: BluetoothGatt?) {
        headingJob?.cancel()
        headingJob = scope.launch {
            delay(1000) // Wait for BLE operations to settle
            while (isActive) {
                val headingChar = gatt?.getService(SERVICE_UUID)
                    ?.getCharacteristic(CHAR_HEADING_UUID)
                if (headingChar != null) {
                    val heading = orientationManager.heading.value
                    headingChar.value = ByteBuffer.allocate(4).putFloat(heading).array()
                    try {
                        gatt.writeCharacteristic(headingChar)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to write heading: ${e.message}")
                    }
                }
                delay(HEADING_SEND_INTERVAL_MS)
            }
        }
    }

    private fun startRssiTracking(gatt: BluetoothGatt?) {
        rssiJob?.cancel()
        rssiJob = scope.launch {
            while (isActive) {
                try {
                    gatt?.readRemoteRssi()
                } catch (_: Exception) {}
                delay(250)
            }
        }
    }

    // ════════════════════════════════════════════
    //  RSSI-BASED DIRECTION ESTIMATION
    // ════════════════════════════════════════════
    private fun updateRssiMap(rssi: Int) {
        val currentHeading = orientationManager.heading.value
        val binIndex = ((currentHeading / 360f) * RSSI_HISTORY_SIZE).toInt()
            .coerceIn(0, RSSI_HISTORY_SIZE - 1)

        // Exponential moving average per bin
        if (rssiByHeadingBin[binIndex] <= -100f) {
            rssiByHeadingBin[binIndex] = rssi.toFloat()
        } else {
            rssiByHeadingBin[binIndex] = rssiByHeadingBin[binIndex] * 0.7f + rssi * 0.3f
        }
        rssiSampleCount++

        // Find the bin with strongest RSSI
        var maxRssi = -100f
        var maxBin = 0
        for (i in rssiByHeadingBin.indices) {
            if (rssiByHeadingBin[i] > maxRssi) {
                maxRssi = rssiByHeadingBin[i]
                maxBin = i
            }
        }

        bestRssiHeading = (maxBin.toFloat() / RSSI_HISTORY_SIZE) * 360f

        // Calculate confidence based on RSSI variance and sample count
        val filledBins = rssiByHeadingBin.count { it > -100f }
        val coverageRatio = filledBins.toFloat() / RSSI_HISTORY_SIZE
        val minRssi = rssiByHeadingBin.filter { it > -100f }.minOrNull() ?: maxRssi
        val rssiRange = maxRssi - minRssi

        // Higher confidence when: more bins filled + larger RSSI variance
        directionConfidence = (coverageRatio * 0.5f + (rssiRange / 20f).coerceIn(0f, 1f) * 0.5f)
            .coerceIn(0f, 1f)
    }

    /**
     * Estimates the direction to the remote device using available data:
     * 1. If remote heading is available: calculate relative bearing
     * 2. RSSI-based peak direction as refinement
     */
    private fun estimateDirection(): Pair<Float, Float> {
        val myHeading = orientationManager.heading.value

        // Primary: use RSSI peak direction if we have enough data
        if (rssiSampleCount > 10 && directionConfidence > 0.2f) {
            // The best RSSI heading indicates the direction the phone was pointing
            // when signal was strongest = direction toward the other device
            val relativeAzimuth = normalizeAngle(bestRssiHeading - myHeading)
            Log.d(TAG, "Direction est: myH=${"%.0f".format(myHeading)}, " +
                    "rssiPeak=${"%.0f".format(bestRssiHeading)}, " +
                    "relAz=${"%.0f".format(relativeAzimuth)}, " +
                    "conf=${"%.2f".format(directionConfidence)}")
            return Pair(relativeAzimuth, directionConfidence)
        }

        // Fallback: if we have remote heading, estimate using compass difference
        if (hasRemoteHeading) {
            // If remote device faces heading X, it's roughly at X+180 from our perspective
            val estimatedBearing = normalizeAngle(remoteHeading + 180f)
            val relativeAzimuth = normalizeAngle(estimatedBearing - myHeading)
            val conf = 0.3f // Low confidence for heading-only estimate
            Log.d(TAG, "Direction est (heading-only): myH=${"%.0f".format(myHeading)}, " +
                    "remH=${"%.0f".format(remoteHeading)}, " +
                    "relAz=${"%.0f".format(relativeAzimuth)}, conf=$conf")
            return Pair(relativeAzimuth, conf)
        }

        return Pair(0f, 0f)
    }

    private fun normalizeAngle(angle: Float): Float {
        var a = angle % 360f
        if (a < -180f) a += 360f
        if (a > 180f) a -= 360f
        return a
    }

    // ════════════════════════════════════════════
    //  UWB RANGING
    // ════════════════════════════════════════════
    private fun startUwbRangingAsController(controleeAddress: ByteArray) {
        val sessionScope = controllerScope ?: return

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
        Log.d(TAG, "=== RANGING CONFIG ===")
        Log.d(TAG, "  uwbConfigType: ${params.uwbConfigType}, hasNativeAoA: $hasNativeAoA")

        val sessionFlow = sessionScope.prepareSession(params)

        sessionFlow.collect { result ->
            when (result) {
                is RangingResult.RangingResultPosition -> {
                    val pos = result.position
                    currentDistance = pos.distance?.value ?: 0f

                    val nativeAzimuth = pos.azimuth?.value
                    val nativeElevation = pos.elevation?.value

                    if (nativeAzimuth != null) {
                        // Use native UWB AoA
                        _state.value = UwbState.Ranging(
                            RangingData(
                                distanceMeters = currentDistance,
                                azimuthDegrees = nativeAzimuth,
                                elevationDegrees = nativeElevation ?: 0f,
                                isDirectionEstimated = false,
                                directionConfidence = 1f,
                                myHeading = orientationManager.heading.value,
                                remoteHeading = remoteHeading
                            )
                        )
                    } else {
                        // Use sensor-based direction estimation
                        val (estimatedAzimuth, confidence) = estimateDirection()
                        _state.value = UwbState.Ranging(
                            RangingData(
                                distanceMeters = currentDistance,
                                azimuthDegrees = estimatedAzimuth,
                                elevationDegrees = 0f,
                                isDirectionEstimated = true,
                                directionConfidence = confidence,
                                myHeading = orientationManager.heading.value,
                                remoteHeading = remoteHeading
                            )
                        )
                    }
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

    fun stop() {
        rangingJob?.cancel()
        rangingJob = null
        headingJob?.cancel()
        headingJob = null
        rssiJob?.cancel()
        rssiJob = null
        gattServer?.close()
        gattServer = null
        gattClient?.close()
        gattClient = null
        try { bluetoothAdapter.bluetoothLeAdvertiser?.stopAdvertising(object : AdvertiseCallback() {}) } catch (_: Exception) {}
        try { bluetoothAdapter.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Exception) {}
        controllerScope = null
        controleeScope = null
        connectedDevice = null
        hasRemoteHeading = false
        rssiSampleCount = 0
        directionConfidence = 0f
        rssiByHeadingBin.fill(-100f)
        orientationManager.stop()
        _state.value = UwbState.Idle
    }

    private fun ByteArray.toHexString() = joinToString(":") { String.format("%02X", it) }
}
