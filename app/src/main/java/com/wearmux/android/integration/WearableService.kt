package com.wearmux.android.integration

import com.wearmux.android.integration.adapters.devices.brilliantsole.BrilliantSoleWristbandWearableSession

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.IBinder
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ServiceLifecycleDispatcher
import com.wearmux.android.R
import com.wearmux.android.integration.CloudConfig
import com.wearmux.android.integration.adapters.BleDeviceState
import com.wearmux.android.integration.adapters.CommandResult
import com.wearmux.android.integration.adapters.WearableCommand
import com.wearmux.android.integration.adapters.WearableDeviceSnapshot
import com.wearmux.android.integration.adapters.WearableId
import com.wearmux.android.integration.adapters.WearableRealtimeSink
import com.wearmux.android.integration.adapters.devices.brilliantsole.BrilliantSoleWristbandBleClient
import com.wearmux.android.integration.adapters.devices.brilliantsole.BrilliantSoleWristbandBleClientApi
import com.wearmux.android.integration.adapters.devices.brilliantsole.BrilliantSoleWristbandWearableAdapter
import com.wearmux.android.integration.adapters.devices.omi.OmiGlassesBleClientApi
import com.wearmux.android.integration.adapters.devices.omi.OmiGlassesWearableAdapter
import com.wearmux.android.integration.adapters.legacy.WearableServiceLegacyBridge
import com.wearmux.android.integration.protocol.DeviceImuState
import com.wearmux.android.integration.api.AtcllClient
import com.wearmux.android.integration.api.CloudLatencyReporter
import com.wearmux.android.integration.api.MqttConfig
import com.wearmux.android.integration.api.WearMuxServerClassifier
import com.wearmux.android.integration.depth.DepthManager
import com.wearmux.android.integration.hub.DefaultDeviceHub
import com.wearmux.android.integration.hub.DeviceDiscoveryScanner
import com.wearmux.android.integration.hub.WearableKind
import com.wearmux.android.integration.inference.InferenceManager
import com.wearmux.android.integration.inference.InferenceMode
import com.wearmux.android.integration.ml.WearMuxOnDeviceClassifier
import com.wearmux.android.integration.modules.android.PhoneAccelSample
import com.wearmux.android.integration.modules.android.PhoneGpsLocation
import com.wearmux.android.integration.modules.android.PhoneSensorManager
import com.wearmux.android.integration.modules.camera.BleCameraPipeline
import com.wearmux.android.integration.modules.camera.GlassesCameraManager
import com.wearmux.android.integration.modules.camera.ImagePipeline
import com.wearmux.android.integration.modules.context.PdrPosition
import com.wearmux.android.integration.modules.context.PedestrianDeadReckoning
import com.wearmux.android.integration.modules.context.RouteManager
import com.wearmux.android.integration.modules.context.SavedRoute
import com.wearmux.android.integration.modules.microphone.AmbientSoundClassifier
import com.wearmux.android.integration.modules.microphone.AudioPipeline
import com.wearmux.android.integration.modules.microphone.GlassesMicrophoneManager
import com.wearmux.android.integration.modules.microphone.GlassesMicrophoneProfile
import com.wearmux.android.integration.modules.microphone.stt.SpeechSegment
import com.wearmux.android.integration.modules.wearos.WatchClient
import com.wearmux.android.integration.observation.Timestamper
import com.wearmux.android.integration.protocol.GlassesImuSample
import com.wearmux.android.integration.protocol.ImuSample
import com.wearmux.android.integration.protocol.PhoneFusedImuSample
import com.wearmux.android.integration.safety.AtcllSafetyAlerts
import com.wearmux.android.integration.safety.CrossingIntentionEvaluator
import com.wearmux.android.integration.safety.CrossingValidationDecision
import com.wearmux.android.integration.safety.CrossingZone
import com.wearmux.android.integration.safety.CrossingZoneManager
import com.wearmux.android.integration.safety.CrossingZoneStore
import com.wearmux.android.integration.safety.CyclistModeDetector
import com.wearmux.android.integration.safety.DefaultSafetyDecisionFeed
import com.wearmux.android.integration.safety.PedestrianSafetyDecision
import com.wearmux.android.integration.safety.SafetyDiagnostics
import com.wearmux.android.integration.safety.SafetyEventBus
import com.wearmux.android.integration.safety.SafetyOrchestrator
import com.wearmux.android.integration.safety.SafetyToggles
import com.wearmux.android.integration.safety.VehicleApproachEvaluator
import com.wearmux.android.integration.sync.TimeSyncManager
import com.wearmux.android.integration.udp.UdpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class CapturedPhoto(val bitmap: android.graphics.Bitmap, val timestamp: String, val index: Int)

data class RecordedAudio(
    val filePath: String,
    val timestamp: String,
    val index: Int,
    val durationSec: Double,
    val sampleRateHz: Int,
)


data class BleConnectionCandidate(
    val address: String,
    val name: String,
    val rssi: Int,
    val kind: WearableKind,
    val sdkDeviceType: String?,
    val ipAddress: String?,
    val isWifiSecure: Boolean?,
)

data class LatencySample(
    val route: String,
    val totalMs: Long,
    val phoneProcessingMs: Long,
    val transportEstimateMs: Long,
    val glassesProcessingEstimateMs: Long,
    val timestamp: String,
)

internal data class GlassesMicrophoneProfileApplyDecision(
    val canApply: Boolean,
    val shouldRestartStream: Boolean,
    val reason: String? = null,
)

internal fun decideGlassesMicrophoneProfileApply(
    glassesState: BleDeviceState,
    micStreaming: Boolean,
): GlassesMicrophoneProfileApplyDecision {
    val isConnected = glassesState == BleDeviceState.READY || glassesState == BleDeviceState.CONNECTED
    if (!isConnected) {
        return GlassesMicrophoneProfileApplyDecision(
            canApply = false,
            shouldRestartStream = false,
            reason = "Omi not connected (state=${glassesState.name})",
        )
    }
    return GlassesMicrophoneProfileApplyDecision(
        canApply = true,
        shouldRestartStream = micStreaming,
    )
}

/** Foreground service: BLE/UDP streaming + safety dispatch + NSD/mDNS + telemetria cloud. */
class WearableService : Service(), LifecycleOwner {

    companion object {
        private const val TAG = "WearableService"
        private const val NOTIFICATION_ID = 1001
        private const val NSD_SERVICE_TYPE = "_omi._udp."
        private const val NSD_SERVICE_NAME = "WearMux"
        const val UDP_PORT = 3000

        internal const val ATCLL_PREFS = "wearmux_cloud_prefs"
        internal const val ATCLL_PREF_URL = "atcll_endpoint"
        internal const val DEPTH_PREF_URL = "depth_endpoint"
        private const val TELEMETRY_PREF_URL = "telemetry_endpoint"
        private const val TELEMETRY_DEFAULT_URL = CloudConfig.DEFAULT_BASE_URL
        internal const val UNIFIED_SERVER_PREF_URL = "unified_server_url"
        internal const val UNIFIED_SERVER_DEFAULT_URL = CloudConfig.DEFAULT_BASE_URL
        internal const val IMU_PREF_URL = "imu_endpoint"
        internal const val MQTT_PREF_ENABLED = "mqtt_enabled"
        internal const val MQTT_PREF_BROKER = "mqtt_broker_url"
        internal const val MQTT_PREF_TOPIC_PREFIX = "mqtt_topic_prefix"
        internal const val IMUCOCO_PREF_ENABLED = "imucoco_enabled"
        internal const val IMUCOCO_PREF_HOST = "imucoco_host"
        internal const val IMUCOCO_PREF_PORT = "imucoco_port"
        internal const val IMUCOCO_PREF_USER_ID = "imucoco_user_id"

        internal const val GLASSES_MIC_TRANSITION_TIMEOUT_MS = 3_000L
        enum class GlassesMicStreamState { IDLE, STARTING, STREAMING, STOPPING, ERROR }
        enum class GlassesCameraStreamState { IDLE, STARTING, STREAMING, STOPPING, ERROR }

        internal val _glassesState = MutableStateFlow(BleDeviceState.DISCONNECTED); val glassesState: StateFlow<BleDeviceState> = _glassesState
        internal val _wristbandState = MutableStateFlow(BleDeviceState.DISCONNECTED); val wristbandState: StateFlow<BleDeviceState> = _wristbandState

        /**
         * Uma entrada por sessão de pulseira activa — com duas pulseiras ligadas
         * há duas entradas, cada uma com o seu MAC address.
         *
         * [_wristbandState] continua a existir para os consumidores legados
         * (tráfego, ML, vibração de alertas): é o **agregado** deste mapa, não
         * uma pulseira em concreto.
         */
        internal val _wristbandDevices = MutableStateFlow<List<WearableDeviceSnapshot>>(emptyList())
        val wristbandDevices: StateFlow<List<WearableDeviceSnapshot>> = _wristbandDevices.asStateFlow()

        /** Mesma ideia para os óculos: uma entrada por sessão activa. */
        internal val _glassesDevices = MutableStateFlow<List<WearableDeviceSnapshot>>(emptyList())
        val glassesDevices: StateFlow<List<WearableDeviceSnapshot>> = _glassesDevices.asStateFlow()

        /**
         * Eventos de **todos** os dispositivos, já identificados.
         *
         * É o canal genérico: cada evento chega com o [com.wearmux.android.integration.adapters.WearableId]
         * da sessão que o emitiu, pelo que o IMU (e o resto) de duas pulseiras
         * pode ser consumido em separado.
         */
        internal val _deviceEvents = MutableSharedFlow<DeviceEvent>(
            replay = 0,
            extraBufferCapacity = 256,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        val deviceEvents: SharedFlow<DeviceEvent> = _deviceEvents.asSharedFlow()

        /**
         * Último estado IMU **por dispositivo** (chaveado pelo MAC).
         *
         * Actualiza à taxa do sensor — usar apenas em ecrãs de diagnóstico,
         * não na lista de dispositivos (que se recompõe a cada amostra).
         */
        internal val _imuByDevice = MutableStateFlow<Map<String, DeviceImuState>>(emptyMap())
        val imuByDevice: StateFlow<Map<String, DeviceImuState>> = _imuByDevice.asStateFlow()

        internal val _esp32State = MutableStateFlow(BleDeviceState.DISCONNECTED); val esp32State: StateFlow<BleDeviceState> = _esp32State
        val wristbandActivity = MutableStateFlow("Waiting for inference...")
        internal val _mlProcessingLocation = MutableStateFlow(MlProcessingLocation.APP); val mlProcessingLocation: StateFlow<MlProcessingLocation> = _mlProcessingLocation
        internal val _mlServerUrl = MutableStateFlow(""); val mlServerUrl: StateFlow<String> = _mlServerUrl
        internal val _udpActive = MutableStateFlow(false); val udpActive: StateFlow<Boolean> = _udpActive
        internal val _udpServerActive = MutableStateFlow(false); val udpServerActive: StateFlow<Boolean> = _udpServerActive
        internal val _latestImuSamples = MutableStateFlow<List<ImuSample>>(emptyList()); val latestImuSamples: StateFlow<List<ImuSample>> = _latestImuSamples
        internal val _latestGlassesImu = MutableStateFlow<GlassesImuSample?>(null); val latestGlassesImu: StateFlow<GlassesImuSample?> = _latestGlassesImu
        internal val _glassesImuStream = MutableSharedFlow<GlassesImuSample>(replay = 0, extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val glassesImuStream: SharedFlow<GlassesImuSample> = _glassesImuStream
        internal val _glassesFusedImuStream = MutableSharedFlow<com.wearmux.android.integration.protocol.GlassesFusedImuSample>(replay = 0, extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val glassesFusedImuStream: SharedFlow<com.wearmux.android.integration.protocol.GlassesFusedImuSample> = _glassesFusedImuStream
        internal val _phoneImuStream = MutableSharedFlow<PhoneFusedImuSample>(replay = 0, extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val phoneImuStream: SharedFlow<PhoneFusedImuSample> = _phoneImuStream
        internal val _wristbandImuStream = MutableSharedFlow<com.wearmux.android.integration.protocol.WristbandImuSample>(replay = 0, extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val wristbandImuStream: SharedFlow<com.wearmux.android.integration.protocol.WristbandImuSample> = _wristbandImuStream
        internal val _wristbandFusedImuStream = MutableSharedFlow<com.wearmux.android.integration.protocol.WristbandFusedImuSample>(replay = 0, extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val wristbandFusedImuStream: SharedFlow<com.wearmux.android.integration.protocol.WristbandFusedImuSample> = _wristbandFusedImuStream
        internal val _latestGlassesQuaternion = MutableStateFlow<FloatArray?>(null); val latestGlassesQuaternion: StateFlow<FloatArray?> = _latestGlassesQuaternion
        internal val _latestGyIntegralDeg = MutableStateFlow<Float?>(null); val latestGyIntegralDeg: StateFlow<Float?> = _latestGyIntegralDeg
        internal val _latestGySpreadDeg = MutableStateFlow<Float?>(null); val latestGySpreadDeg: StateFlow<Float?> = _latestGySpreadDeg
        internal val _latestGxIntegralDeg = MutableStateFlow<Float?>(null)
        internal val _latestGzIntegralDeg = MutableStateFlow<Float?>(null)
        internal val _imuStreamingEnabled = MutableStateFlow(false); val imuStreamingEnabled: StateFlow<Boolean> = _imuStreamingEnabled
        internal val _stats = MutableStateFlow(""); val stats: StateFlow<String> = _stats
        internal val _glassesBattery = MutableStateFlow(-1); val glassesBattery: StateFlow<Int> = _glassesBattery
        internal val _glassesFirmware = MutableStateFlow(""); val glassesFirmware: StateFlow<String> = _glassesFirmware
        internal val _wristbandBattery = MutableStateFlow(-1); val wristbandBattery: StateFlow<Int> = _wristbandBattery
        internal val _wristbandFirmware = MutableStateFlow(""); val wristbandFirmware: StateFlow<String> = _wristbandFirmware
        internal val _cameraStatus = MutableStateFlow(-1); val cameraStatus: StateFlow<Int> = _cameraStatus
        internal val _latestCameraBitmap = MutableStateFlow<android.graphics.Bitmap?>(null); val latestCameraBitmap: StateFlow<android.graphics.Bitmap?> = _latestCameraBitmap
        internal val _phoneCameraBitmap = MutableStateFlow<android.graphics.Bitmap?>(null); val phoneCameraBitmap: StateFlow<android.graphics.Bitmap?> = _phoneCameraBitmap
        internal val _cameraSource = MutableStateFlow(CameraSource.PHONE); val cameraSource: StateFlow<CameraSource> = _cameraSource

        /** Carimbo do Timestamper para o último bitmap da câmara do telemóvel. */
        @Volatile internal var phoneCameraBitmapAtMs: Long = 0L

        fun updatePhoneCameraBitmap(bitmap: android.graphics.Bitmap) {
            _phoneCameraBitmap.value = bitmap
            phoneCameraBitmapAtMs = Timestamper.SYSTEM.now()
        }
        fun updateCameraSource(source: CameraSource) {
            if (_cameraSource.value == source) return
            _cameraSource.value = source
            if (source == CameraSource.GLASSES) _phoneCameraBitmap.value = null
        }

        internal val _latestBitmap = MutableStateFlow<android.graphics.Bitmap?>(null); val latestBitmap: StateFlow<android.graphics.Bitmap?> = _latestBitmap
        internal val _bleLog = MutableStateFlow(""); val bleLog: StateFlow<String> = _bleLog
        internal val _latestPhoto = MutableStateFlow<Bitmap?>(null); val latestPhoto: StateFlow<Bitmap?> = _latestPhoto
        internal val _photoCount = MutableStateFlow(0); val photoCount: StateFlow<Int> = _photoCount
        internal val _isStreaming = MutableStateFlow(false); val isStreaming: StateFlow<Boolean> = _isStreaming
        internal val _streamFps = MutableStateFlow(0f); val streamFps: StateFlow<Float> = _streamFps
        internal val _streamFrameCount = MutableStateFlow(0); val streamFrameCount: StateFlow<Int> = _streamFrameCount
        internal val _lastFrameTimestampMs = MutableStateFlow<Long?>(null); val lastFrameTimestampMs: StateFlow<Long?> = _lastFrameTimestampMs
        internal val _cameraStreamHealth = MutableStateFlow(com.wearmux.android.integration.modules.camera.CameraStreamHealth.EMPTY)
        val cameraStreamHealth: StateFlow<com.wearmux.android.integration.modules.camera.CameraStreamHealth> = _cameraStreamHealth
        internal val _glassesConnectedAddress = MutableStateFlow<String?>(null); val glassesConnectedAddress: StateFlow<String?> = _glassesConnectedAddress
        internal val _allPhotos = MutableStateFlow<List<CapturedPhoto>>(emptyList()); val allPhotos: StateFlow<List<CapturedPhoto>> = _allPhotos
        internal val _glassesIp = MutableStateFlow<String?>(null); val glassesIp: StateFlow<String?> = _glassesIp
        internal val _bleCandidates = MutableStateFlow<List<BleConnectionCandidate>>(emptyList()); val bleCandidates: StateFlow<List<BleConnectionCandidate>> = _bleCandidates
        internal val _candidateScanRunning = MutableStateFlow(false); val candidateScanRunning: StateFlow<Boolean> = _candidateScanRunning
        internal val _glassesMicStreaming = MutableStateFlow(false); val glassesMicStreaming: StateFlow<Boolean> = _glassesMicStreaming
        internal val _glassesMicState = MutableStateFlow(GlassesMicStreamState.IDLE); val glassesMicStreamState: StateFlow<GlassesMicStreamState> = _glassesMicState
        internal val _glassesCameraState = MutableStateFlow(GlassesCameraStreamState.IDLE); val glassesCameraStreamState: StateFlow<GlassesCameraStreamState> = _glassesCameraState
        internal val _glassesConnectionMode = MutableStateFlow(GlassesConnectionMode.BLE); val glassesConnectionMode: StateFlow<GlassesConnectionMode> = _glassesConnectionMode
        internal val _glassesWifiSupported = MutableStateFlow(false); val glassesWifiSupported: StateFlow<Boolean> = _glassesWifiSupported
        internal val _glassesWifiConnectionEnabled = MutableStateFlow<Boolean?>(null); val glassesWifiConnectionEnabled: StateFlow<Boolean?> = _glassesWifiConnectionEnabled
        internal val _glassesWifiConnected = MutableStateFlow<Boolean?>(null); val glassesWifiConnected: StateFlow<Boolean?> = _glassesWifiConnected
        internal val _glassesWifiSecure = MutableStateFlow<Boolean?>(null); val glassesWifiSecure: StateFlow<Boolean?> = _glassesWifiSecure
        internal val _glassesMicStatusText = MutableStateFlow("IDLE"); val glassesMicStatusText: StateFlow<String> = _glassesMicStatusText
        internal val _glassesMicDataText = MutableStateFlow("No data"); val glassesMicDataText: StateFlow<String> = _glassesMicDataText
        internal val _glassesMicSampleRateHz = MutableStateFlow(16_000); val glassesMicSampleRateHz: StateFlow<Int> = _glassesMicSampleRateHz
        internal val _glassesMicBitDepth = MutableStateFlow(8); val glassesMicBitDepth: StateFlow<Int> = _glassesMicBitDepth
        internal val _glassesMicPlaybackSupported = MutableStateFlow(true); val glassesMicPlaybackSupported: StateFlow<Boolean> = _glassesMicPlaybackSupported
        internal val _audioRecordingActive = MutableStateFlow(false); val audioRecordingActive: StateFlow<Boolean> = _audioRecordingActive
        internal val _recordedAudios = MutableStateFlow<List<RecordedAudio>>(emptyList()); val recordedAudios: StateFlow<List<RecordedAudio>> = _recordedAudios
        internal val _kwsConnected = MutableStateFlow(false); val kwsConnected: StateFlow<Boolean> = _kwsConnected
        internal val _speechSegments = MutableStateFlow<List<SpeechSegment>>(emptyList()); val speechSegments: StateFlow<List<SpeechSegment>> = _speechSegments
        internal val _lastRecognizedText = MutableStateFlow(""); val lastRecognizedText: StateFlow<String> = _lastRecognizedText
        internal val _latestPhotoLatency = MutableStateFlow<LatencySample?>(null); val latestPhotoLatency: StateFlow<LatencySample?> = _latestPhotoLatency
        internal val _latestMicrophoneLatency = MutableStateFlow<LatencySample?>(null); val latestMicrophoneLatency: StateFlow<LatencySample?> = _latestMicrophoneLatency
        internal val _phoneGps = MutableStateFlow<PhoneGpsLocation?>(null); val phoneGps: StateFlow<PhoneGpsLocation?> = _phoneGps
        internal val _phoneAccel = MutableStateFlow<PhoneAccelSample?>(null); val phoneAccel: StateFlow<PhoneAccelSample?> = _phoneAccel
        internal val _phoneSensorsActive = MutableStateFlow(false); val phoneSensorsActive: StateFlow<Boolean> = _phoneSensorsActive
        internal val _pdrPosition = MutableStateFlow<PdrPosition?>(null); val pdrPosition: StateFlow<PdrPosition?> = _pdrPosition
        internal val _pdrStepCount = MutableStateFlow(0); val pdrStepCount: StateFlow<Int> = _pdrStepCount
        internal val _savedRoutes = MutableStateFlow<List<SavedRoute>>(emptyList()); val savedRoutes: StateFlow<List<SavedRoute>> = _savedRoutes
        internal val _activeRoute = MutableStateFlow<SavedRoute?>(null); val activeRoute: StateFlow<SavedRoute?> = _activeRoute
        internal val _routeRecording = MutableStateFlow(false); val routeRecording: StateFlow<Boolean> = _routeRecording
        internal val _routeRecordingWaypointCount = MutableStateFlow(0); val routeRecordingWaypointCount: StateFlow<Int> = _routeRecordingWaypointCount
        internal val _routeRecordingWaypoints = MutableStateFlow<List<Pair<Double, Double>>>(emptyList()); val routeRecordingWaypoints: StateFlow<List<Pair<Double, Double>>> = _routeRecordingWaypoints
        internal val _glassesInferenceMode = MutableStateFlow(InferenceMode.LOCAL); val glassesInferenceMode: StateFlow<InferenceMode> = _glassesInferenceMode
        internal val _glassesInferenceCloudUrl = MutableStateFlow(CloudConfig.DETECT_URL); val glassesInferenceCloudUrl: StateFlow<String> = _glassesInferenceCloudUrl
        internal val _watchState = MutableStateFlow(WatchClient.State.DISCONNECTED); val watchState: StateFlow<WatchClient.State> = _watchState
        internal val _watchName = MutableStateFlow<String?>(null); val watchName: StateFlow<String?> = _watchName
        internal val _watchBattery = MutableStateFlow(-1); val watchBattery: StateFlow<Int> = _watchBattery
        internal val _watchSampleRateHz = MutableStateFlow(100); val watchSampleRateHz: StateFlow<Int> = _watchSampleRateHz
        internal val _watchSamplesPerSec = MutableStateFlow(0); val watchSamplesPerSec: StateFlow<Int> = _watchSamplesPerSec
        internal val _watchHeartRateBpm = MutableStateFlow(-1); val watchHeartRateBpm: StateFlow<Int> = _watchHeartRateBpm
        internal val _watchLastError = MutableStateFlow<String?>(null); val watchLastError: StateFlow<String?> = _watchLastError
        internal val _watchImuStream = MutableSharedFlow<ImuSample>(replay = 0, extraBufferCapacity = 256); val watchImuStream: SharedFlow<ImuSample> = _watchImuStream
        internal val _navisensImuSource = MutableStateFlow(NavisensImuSource.PHONE); val navisensImuSource: StateFlow<NavisensImuSource> = _navisensImuSource
        internal val _fusedImuStream = MutableSharedFlow<com.wearmux.android.integration.protocol.GlassesImuSample>(replay = 0, extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val fusedImuStream: SharedFlow<com.wearmux.android.integration.protocol.GlassesImuSample> = _fusedImuStream
        internal val _fusedImuSourceCount = MutableStateFlow(0); val fusedImuSourceCount: StateFlow<Int> = _fusedImuSourceCount
        internal val _safetyUc1Enabled = MutableStateFlow(false); val safetyUc1Enabled: StateFlow<Boolean> = _safetyUc1Enabled
        internal val _safetyUc3Enabled = MutableStateFlow(false); val safetyUc3Enabled: StateFlow<Boolean> = _safetyUc3Enabled
        internal val _crossingZones = MutableStateFlow<List<CrossingZone>>(emptyList()); val crossingZones: StateFlow<List<CrossingZone>> = _crossingZones
        internal val _pedestrianDecision = MutableStateFlow<PedestrianSafetyDecision>(PedestrianSafetyDecision.Safe); val pedestrianDecision: StateFlow<PedestrianSafetyDecision> = _pedestrianDecision
        internal val _crossingDecision = MutableStateFlow<CrossingValidationDecision>(CrossingValidationDecision.NotRequested); val crossingDecision: StateFlow<CrossingValidationDecision> = _crossingDecision
        internal val _osmZonesStatus = MutableStateFlow(CrossingZoneManager.OsmStatus.IDLE); val osmZonesStatus: StateFlow<CrossingZoneManager.OsmStatus> = _osmZonesStatus
        internal val _safetyLog = MutableStateFlow<List<String>>(emptyList()); val safetyLog: StateFlow<List<String>> = _safetyLog
        internal val _headRotationSpreadDeg = MutableStateFlow(0f); val headRotationSpreadDeg: StateFlow<Float> = _headRotationSpreadDeg
        internal val _motionPeakCount = MutableStateFlow(0); val motionPeakCount: StateFlow<Int> = _motionPeakCount
        internal val _decelerationRatio = MutableStateFlow(1f); val decelerationRatio: StateFlow<Float> = _decelerationRatio
        internal val _imuRateHz = MutableStateFlow(0); val imuRateHz: StateFlow<Int> = _imuRateHz

        internal fun appendSafetyLog(msg: String) {
            val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.getDefault()).format(java.util.Date())
            val line = "[$ts] $msg"
            _safetyLog.value = (_safetyLog.value + line).takeLast(50)
            Log.d("SafetyLog", line)
        }

        internal val _safetyUc1_2Enabled = MutableStateFlow(false); val safetyUc1_2Enabled: StateFlow<Boolean> = _safetyUc1_2Enabled
        internal val _safetyUc1_4StrictEnabled = MutableStateFlow(false); val safetyUc1_4StrictEnabled: StateFlow<Boolean> = _safetyUc1_4StrictEnabled
        internal val _safetyUc4_5Enabled = MutableStateFlow(false); val safetyUc4_5Enabled: StateFlow<Boolean> = _safetyUc4_5Enabled
        internal val _vehicleApproachDecision = MutableStateFlow<VehicleApproachEvaluator.Decision>(VehicleApproachEvaluator.Decision.Clear); val vehicleApproachDecision: StateFlow<VehicleApproachEvaluator.Decision> = _vehicleApproachDecision
        internal val _safetyUc2Enabled = MutableStateFlow(false); val safetyUc2Enabled: StateFlow<Boolean> = _safetyUc2Enabled
        internal val _safetyUc3IncomingEnabled = MutableStateFlow(false); val safetyUc3IncomingEnabled: StateFlow<Boolean> = _safetyUc3IncomingEnabled
        internal val _safetyUc4_3Enabled = MutableStateFlow(false); val safetyUc4_3Enabled: StateFlow<Boolean> = _safetyUc4_3Enabled
        internal val _safetyUc1_4Enabled = MutableStateFlow(false); val safetyUc1_4Enabled: StateFlow<Boolean> = _safetyUc1_4Enabled
        internal val _cyclistMode = MutableStateFlow(CyclistModeDetector.Mode.UNKNOWN); val cyclistMode: StateFlow<CyclistModeDetector.Mode> = _cyclistMode
        internal val _atcllStatus = MutableStateFlow(AtcllClient.Status.OFFLINE); val atcllStatus: StateFlow<AtcllClient.Status> = _atcllStatus
        internal val _atcllEndpoint = MutableStateFlow<String?>(null); val atcllEndpoint: StateFlow<String?> = _atcllEndpoint
        internal val _unifiedServerUrl = MutableStateFlow(UNIFIED_SERVER_DEFAULT_URL); val unifiedServerUrl: StateFlow<String> = _unifiedServerUrl
        internal val _mqttConfig = MutableStateFlow(MqttConfig()); val mqttConfig: StateFlow<MqttConfig> = _mqttConfig
        internal val _imuCoCoConfig = MutableStateFlow(com.wearmux.android.integration.api.ImuCoCoSinkConfig())
        val imuCoCoConfig: StateFlow<com.wearmux.android.integration.api.ImuCoCoSinkConfig> = _imuCoCoConfig

        var instance: WearableService? = null
            private set

        private val UDP_DBG_KEYWORDS = listOf("handshake", "UDP socket opened", "session ended",
            "timeout", "error", "connected", "confirmed")
        private val NOISY_PREFIXES = listOf(
            "UDP DBG: datagram received", "UDP DBG: socket datagram parsed",
            "UDP DBG: RX socket MESSAGE", "UDP DBG: MESSAGE received", "UDP DBG: routing MESSAGE",
            "imageSize=", "Image expected:", "checkAndAssemble(",
        )

        fun appendLog(msg: String) {
            if (msg.startsWith("UDP DBG:") && UDP_DBG_KEYWORDS.none { msg.contains(it, ignoreCase = true) }) return
            if (NOISY_PREFIXES.any { msg.startsWith(it) }) return
            val timestamp = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.getDefault()).format(java.util.Date())
            val current = _bleLog.value
            val trimmed = current.lines().takeLast(100).joinToString("\n").let { if (it == current) current else it }
            _bleLog.value = if (trimmed.isEmpty()) "[$timestamp] $msg" else "$trimmed\n[$timestamp] $msg"
            Log.d(TAG, msg)
        }

        fun clearLog() { _bleLog.value = "" }
    }

    internal val dispatcher = ServiceLifecycleDispatcher(this)
    override val lifecycle: Lifecycle get() = dispatcher.lifecycle

    internal val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    internal val wifiUdpCallbacks = object : com.wearmux.android.integration.udp.WifiUdpRecoveryCoordinator.Callbacks {
        override val glassesConnectionMode get() = _glassesConnectionMode.value
        override val glassesIp get() = _glassesIp.value
        override val isStreaming get() = _isStreaming.value
        override val isAudioRecording get() = _audioRecordingActive.value
        override val isGlassesMicStreaming get() = _glassesMicStreaming.value
        override fun setGlassesState(state: BleDeviceState) { _glassesState.value = state }
        override fun setGlassesMicStreaming(v: Boolean) { _glassesMicStreaming.value = v }
        override fun setGlassesMicStatus(text: String) { _glassesMicStatusText.value = text }
        override fun setGlassesMicDataText(text: String) { _glassesMicDataText.value = text }
        override fun setUdpActive(v: Boolean) { _udpActive.value = v }
        override fun setGlassesIp(ip: String) { _glassesIp.value = ip }
        override fun onPersistAudioOnDisconnect() {
            _audioRecordingActive.value = false
            persistAudioRecording()?.let { rec ->
                _recordedAudios.value = _recordedAudios.value + rec
                appendLog("✅ Recording saved (#${rec.index}) ${"%.1f".format(rec.durationSec)}s @${rec.sampleRateHz}Hz")
            }
            audioRecordPcm = ByteArrayOutputStream(); audioRecordSamples = 0L
        }
        override fun resetPhotoState() { photoCaptureInFlight = false }
        override fun updateWristbandTrafficProfile(reason: String) = this@WearableService.updateWristbandTrafficProfile(reason)
        override fun isWifiCredentialsSent() = wifiCredentialsSent
    }

    internal val wifiUdpRecovery by lazy {
        com.wearmux.android.integration.udp.WifiUdpRecoveryCoordinator(
            scope = serviceScope, glassesClient = { glassesBleClient ?: throw IllegalStateException("Omi not connected") }, wifiLock = udpWifiLock,
            streamTargetFps = ::streamTargetFps, onLog = ::appendLog, callbacks = wifiUdpCallbacks,
        )
    }
    internal val glassesConnectedViaUdp: Boolean get() = wifiUdpRecovery.isConnected
    @Volatile internal var wifiCredentialsSent = false

    internal val scanAndConnect by lazy {
        com.wearmux.android.integration.hub.DeviceDiscoveryCoordinator(
            serviceScope, deviceHub, capabilityScanner,
            { _glassesState.value }, ::appendLog,
        )
    }
    internal var glassesMicFrameCount = 0L
    internal var glassesMicLastUiUpdateMs = 0L
    internal var glassesMicTransitionAtMs = 0L
    internal var audioRecordPcm = ByteArrayOutputStream()
    internal var audioRecordSamples = 0L
    internal var audioRecordSampleRate = 16_000
    internal val streamFpsTimestamps = mutableListOf<Long>()
    internal var wristbandSensorRateAppliedMs = -1

    /**
     * Estado por sessão de pulseira (chaveado pelo MAC).
     *
     * Os flows globais [_wristbandState]/[_wristbandBattery]/
     * [_wristbandFirmware] são o agregado destes mapas — ver
     * `WearableServiceDeviceState.kt`.
     */
    internal val wristbandStatesById = mutableMapOf<WearableId, BleDeviceState>()
    internal val wristbandBatteryById = mutableMapOf<WearableId, Int>()
    internal val wristbandFirmwareById = mutableMapOf<WearableId, String>()
    /** Actividade ML por pulseira (chaveada pelo MAC). */
    internal val wristbandActivityById = mutableMapOf<WearableId, String>()

    /** Contadores IMU por dispositivo (chaveados pelo MAC). */
    internal val imuTracker = com.wearmux.android.integration.modules.sensors.DeviceImuTracker()

    /**
     * Pulseira que alimenta a fusão co-axial.
     *
     * A fusão tem **uma** fonte de pulso: com várias pulseiras ligadas, uma é
     * a primária e as restantes **não** são misturadas nela — cada wearable
     * mantém os seus próprios dados (ver `_imuByDevice`).
     */
    @Volatile internal var primaryWristbandId: WearableId? = null
    @Volatile internal var photoCaptureInFlight = false
    internal var photoCaptureTimeoutJob: Job? = null

    /** Writer CSV partilhado por todos os backends de latência. */
    internal val latencyCsvWriter: com.wearmux.android.integration.latency.LatencyCsvWriter by lazy {
        com.wearmux.android.integration.latency.LatencyCsvWriter(
            getExternalFilesDir("benchmarks") ?: filesDir
        )
    }

    internal val photoLatencyTracker by lazy {
        com.wearmux.android.integration.latency.PhotoLatencyTracker(
            ::currentRouteLabel, ::currentTransportEstimateMs, ::benchLog,
            { _latestPhotoLatency.value = it }, ::appendLog,
        )
    }
    internal val microphoneLatencyTracker by lazy {
        com.wearmux.android.integration.latency.MicrophoneLatencyTracker(
            ::currentRouteLabel, ::currentTransportEstimateMs, ::benchLog,
            { _latestMicrophoneLatency.value = it }, ::appendLog,
        )
    }
    internal var lastBleTransportMs: Long = 30L
    internal val imuMlBenchmarkRunner by lazy {
        com.wearmux.android.integration.latency.ImuMlBenchmarkRunner(
            serviceScope, cloudLatencyReporter!!, ::currentRouteLabel, ::benchLog, ::appendLog,
            latestInferenceProvider = {
                com.wearmux.android.integration.latency.ImuMlBenchmarkRunner.InferenceSnapshot(
                    latestInferenceClass, latestInferenceScore, latestInferenceTsMs,
                )
            },
        )
    }
    @Volatile internal var latestInferenceClass: String = "unknown"
    @Volatile internal var latestInferenceScore: Float = 0f
    @Volatile internal var latestInferenceTsMs: Long = 0L
    internal var onDeviceClassifier: WearMuxOnDeviceClassifier? = null
    internal var serverClassifier: WearMuxServerClassifier? = null
    internal val serverInferenceInFlight = AtomicBoolean(false)

    internal val kwsCoordinator by lazy {
        com.wearmux.android.integration.modules.microphone.stt.SherpaKwsCoordinator(
            context = this, scope = serviceScope,
            onConnectedChanged = { _kwsConnected.value = it }, onLog = ::appendLog,
            onKeyword = { keyword, observedAtMs ->
                _lastRecognizedText.value = keyword
                _speechSegments.value = listOf(SpeechSegment(0f, 0f, keyword, completed = true))
                cloudKwsForwarder.submit(keyword, observedAtMs)
            },
            glassesMicStreaming = { _glassesMicStreaming.value },
            csvWriter = latencyCsvWriter,
        )
    }
    internal val kwsSession get() = kwsCoordinator.activeSession
    internal val routeRecording by lazy {
        com.wearmux.android.integration.modules.context.RouteRecordingController(
            routeManager, { _phoneSensorsActive.value }, { _phoneGps.value },
            _routeRecordingWaypointCount, ::startPhoneSensorsInternal, ::appendLog,
        )
    }
    internal val routeImuOnly get() = routeRecording.routeImuOnly
    internal val waitingForAnchorFix get() = routeRecording.waitingForAnchorFix
    internal val glassesQuaternionTracker by lazy {
        com.wearmux.android.integration.protocol.GlassesQuaternionTracker(_latestGlassesQuaternion)
    }
    internal val latestGlassesQuaternionMs get() = glassesQuaternionTracker.latestMs
    internal val glassesGyroIntegrators by lazy {
        com.wearmux.android.integration.safety.GlassesGyroIntegrators(
            _latestGyIntegralDeg, _latestGySpreadDeg, _latestGxIntegralDeg, _latestGzIntegralDeg,
        )
    }

    /**
     * Identifica uma pulseira pelo `adapterId` da **sessão** — o `DeviceHub`
     * guarda sessões ([com.wearmux.android.integration.adapters.WearableSession]),
     * não adapters. Um `filterIsInstance` sobre as sessões por um adapter nunca
     * casa, pelo que a antiga property `wristbandWearableAdapter` lançava
     * sempre que era acedida.
     */
    internal lateinit var deviceHub: DefaultDeviceHub
    internal var wearableBridge: WearableServiceLegacyBridge? = null
    internal val wearableRealtimeSink = object : WearableRealtimeSink {
        override fun onCameraChunk(id: WearableId, subType: Int, bytes: ByteArray) = handleGlassesCameraData(subType, bytes)
        override fun onStreamingJpeg(id: WearableId, jpegBytes: ByteArray) = handleStreamingJpeg(jpegBytes)
        override fun onCameraImageFile(id: WearableId, bytes: ByteArray) = handleGlassesCameraImageFile(bytes)
        override fun onPhotoJpeg(id: WearableId, jpegBytes: ByteArray, orientationDeg: Int) =
            handleGlassesPhoto(jpegBytes, orientationDeg)
        override fun onAudioPacket(id: WearableId, bytes: ByteArray, codecId: Int?) {
            Log.d(TAG, "DBG realtimeSink.onAudioPacket ${bytes.size}B codec=$codecId udp=${_udpActive.value}")
            handleGlassesAudioPacket(bytes)
        }
        override fun onImuPacket(id: WearableId, bytes: ByteArray) = handleGlassesImuPacket(bytes)
        override fun onImuSample(id: WearableId, sample: ImuSample, timestampRaw16: Int, timestampEstimatedMs: Long) =
            handleWristbandImuSample(id, sample, timestampRaw16, timestampEstimatedMs)
        override fun onQuaternion(id: WearableId, quaternion: FloatArray) = handleGlassesQuaternion(quaternion)
        override fun onGlassesFusedSample(id: WearableId, sample: com.wearmux.android.integration.protocol.GlassesFusedImuSample) {
            WearableService._glassesFusedImuStream.tryEmit(sample)
        }
        override fun onWristbandFusedSample(id: WearableId, sample: com.wearmux.android.integration.protocol.WristbandFusedImuSample) {
            WearableService._wristbandFusedImuStream.tryEmit(sample.copy(instanceId = id.raw))
        }
        override fun onTfliteInference(id: WearableId, label: String, score: Float, timestampEstimatedMs: Long, values: FloatArray) =
            handleWristbandTfliteInference(id, label, score, timestampEstimatedMs, values)
    }
    internal val legacyGlassesClientId = WearableId("__legacy_omi__")
    internal val legacyWristbandClientId = WearableId("__legacy_sole__")
    internal lateinit var capabilityScanner: DeviceDiscoveryScanner
    internal lateinit var udpServer: UdpServer
    internal lateinit var audioPipeline: AudioPipeline
    internal lateinit var imagePipeline: ImagePipeline
    internal val cameraMetrics = com.wearmux.android.integration.modules.camera.CameraMetrics(
        transportLabelProvider = {
            when {
                glassesConnectedViaUdp -> "UDP"
                _glassesState.value == BleDeviceState.CONNECTED -> "BLE"
                else -> "NONE"
            }
        },
        targetFpsProvider = { if (_isStreaming.value) streamTargetFps() else 0 },
    )
    internal lateinit var bleCameraPipeline: BleCameraPipeline

    /** Instância única partilhada por módulos e clientes de API. */
    internal val timestamper = Timestamper.SYSTEM

    @Volatile internal var latestCameraJpeg: ByteArray? = null

    /** Carimbo do [timestamper] no instante em que [latestCameraJpeg] saiu da aquisição. */
    @Volatile internal var latestCameraJpegAtMs: Long = 0L
    @Volatile internal var latestYoloDetections: List<com.wearmux.android.Detection> = emptyList()
    @Volatile internal var latestYoloDetectionsMs: Long = 0L
    internal lateinit var glassesCameraManager: GlassesCameraManager
    internal lateinit var glassesMicrophoneManager: GlassesMicrophoneManager
    internal lateinit var timeSyncManager: TimeSyncManager
    internal var cloudLatencyReporter: CloudLatencyReporter? = null
    internal lateinit var watchClient: WatchClient
    internal lateinit var crossingZoneStore: CrossingZoneStore
    internal lateinit var crossingZoneManager: CrossingZoneManager
    internal lateinit var safetyDiagnostics: SafetyDiagnostics
    internal val safetyToggles = SafetyToggles()
    internal val safetyDecisionFeed = DefaultSafetyDecisionFeed()
    internal val cloudZoneSync by lazy {
        com.wearmux.android.integration.api.CloudZoneSync(
            serviceScope, { _unifiedServerUrl.value }, { _crossingZones.value },
        )
    }
    /** Transporte alternativo das observações: mesmo payload, tópicos MQTT. */
    internal val mqttPublisher by lazy {
        com.wearmux.android.integration.api.MqttObservationPublisher(
            scope = serviceScope, config = { _mqttConfig.value }, onLog = ::appendLog,
        )
    }
    /** Sink UDP para o IMUCoCo: streams não-fundidos por dispositivo, nunca o CoAxialImuFusion. */
    internal val imuCoCoSink by lazy {
        com.wearmux.android.integration.modules.sensors.ImuUdpTriStreamSink(
            scope = serviceScope,
            config = { _imuCoCoConfig.value },
            glassesImuStream = glassesFusedImuStream,
            watchImuStream = watchClient.watchFusedImuStream,
            phoneImuStream = phoneImuStream,
            wristbandImuStream = wristbandFusedImuStream,
            isGlassesActive = { _glassesState.value.isOnlineBle() },
            isWatchActive = { _watchState.value == com.wearmux.android.integration.modules.wearos.WatchClient.State.STREAMING },
            isPhoneActive = { _phoneSensorsActive.value },
            isWristbandActive = { _wristbandState.value.isOnlineBle() },
        )
    }
    internal val cloudKwsForwarder by lazy {
        com.wearmux.android.integration.api.CloudKwsForwarder(
            serviceScope,
            baseUrlProvider = { _unifiedServerUrl.value },
            mqttPublish = mqttPublisher::publish,
        )
    }
    internal lateinit var safetyOrchestrator: SafetyOrchestrator
    internal lateinit var atcllClient: AtcllClient
    internal lateinit var telemetryReporter: com.wearmux.android.integration.consumer.TelemetryReporter
    internal val glassesPoseReporter by lazy {
        com.wearmux.android.integration.api.GlassesPoseReporter(
            serviceScope, fusionHttpClient, { _latestGlassesQuaternion.value }, { latestGlassesQuaternionMs },
            mqttPublish = mqttPublisher::publish,
        )
    }
    internal val fusionHttpClient = okhttp3.OkHttpClient.Builder().apply {
        val ms = java.util.concurrent.TimeUnit.MILLISECONDS
        connectTimeout(3_000, ms); readTimeout(3_000, ms); writeTimeout(3_000, ms)
        retryOnConnectionFailure(true)
    }.build()
    internal val safetyEventBus = com.wearmux.android.integration.safety.SafetyEventBus()
    internal val coAxialImuFusion = com.wearmux.android.integration.modules.sensors.CoAxialImuFusion(serviceScope)
    internal val crossingZoneTracker = com.wearmux.android.integration.safety.CrossingZoneTracker()
    internal val cyclistDetector = CyclistModeDetector()
    internal val intentionEvaluator = CrossingIntentionEvaluator()
    internal val atcllAlerts = AtcllSafetyAlerts()
    internal val ambientSoundClassifier: AmbientSoundClassifier by lazy {
        val yamnet = com.wearmux.android.integration.modules.microphone.YamnetClassifier.tryLoad(this)
        if (yamnet != null) appendLog("🎵 YAMNet loaded (UC4.3 with 521 classes)")
        else appendLog("🎵 YAMNet not found — UC4.3 in heuristic mode (RMS)")
        AmbientSoundClassifier(yamnet)
    }
    val depthManager by lazy { DepthManager(csvWriter = latencyCsvWriter) }
    internal val imuSampleTotalCounter = java.util.concurrent.atomic.AtomicLong(0)
    internal val cyclistVehicleAlert = com.wearmux.android.integration.safety.CyclistVehicleAlertEvaluator()
    internal val ttsEngine by lazy {
        com.wearmux.android.integration.modules.android.TextToSpeechEngine(this)
            .also { appendLog("🗣 TTS engine initialized (UC4.5)") }
    }
    internal val conversationTranscriber by lazy { com.wearmux.android.integration.safety.ConversationTranscriber(ttsEngine) }
    internal val visualAssistantEvaluator by lazy { com.wearmux.android.integration.safety.VisualAssistantEvaluator(ttsEngine) }
    internal val vehicleApproachEvaluator = VehicleApproachEvaluator()

    internal val nsdRegistration by lazy {
        com.wearmux.android.integration.network.NsdServiceRegistration(this, NSD_SERVICE_NAME, NSD_SERVICE_TYPE, UDP_PORT)
    }
    internal val udpWifiLock by lazy { com.wearmux.android.integration.network.UdpWifiLock(this) }

    internal lateinit var phoneSensors: PhoneSensorManager
    internal lateinit var pdr: PedestrianDeadReckoning
    internal fun isPdrReady() = ::pdr.isInitialized
    internal lateinit var routeManager: RouteManager
    lateinit var glassesInferenceManager: InferenceManager
        private set
    @Volatile internal var glassesRawAudioCodec: Int = -1

    override fun onBind(intent: Intent?): IBinder? {
        dispatcher.onServicePreSuperOnBind()
        return null
    }
    internal fun currentSessionId(adapterId: String): WearableId? =
        if (!::deviceHub.isInitialized) null
        else deviceHub.sessions.value.values.firstOrNull { it.adapterId == adapterId }?.id

    internal fun currentGlassesSessionId(): WearableId? = currentSessionId(OmiGlassesWearableAdapter.ADAPTER_ID)
    
    internal fun currentWristbandSessionId(): WearableId? = currentSessionId(BrilliantSoleWristbandWearableAdapter.ADAPTER_ID)

    // Novo: Procura a sessão ativa no DeviceHub e extrai o cliente correspondente
    internal fun currentGlassesClient(): OmiGlassesBleClientApi? {
        val session = deviceHub.sessions.value.values.firstOrNull { it.adapterId == OmiGlassesWearableAdapter.ADAPTER_ID }
        return (session as? com.wearmux.android.integration.adapters.devices.omi.OmiGlassesWearableSession)?.client
    }

    internal fun currentWristbandClient(): BrilliantSoleWristbandBleClientApi? {
        val session = deviceHub.sessions.value.values.firstOrNull { it.adapterId == BrilliantSoleWristbandWearableAdapter.ADAPTER_ID }
        return (session as? BrilliantSoleWristbandWearableSession)?.client
    }

    /**
     * Todas as pulseiras ligadas, não só a primeira.
     *
     * Com várias pulseiras em simultâneo, os comandos que devem chegar a
     * **todas** (perfil de tráfego IMU, vibração de alertas de segurança) têm
     * de iterar esta lista — antes só a primeira sessão era alcançada.
     */
    internal fun currentWristbandClients(): List<BrilliantSoleWristbandBleClientApi> {
        if (!::deviceHub.isInitialized) return emptyList()
        return deviceHub.sessions.value.values
            .filterIsInstance<BrilliantSoleWristbandWearableSession>()
            .map { it.client }
    }

    /** Sessão de pulseira com um MAC específico (usado para desligar uma só). */
    internal fun wristbandSessionId(mac: String): WearableId? {
        if (!::deviceHub.isInitialized) return null
        return deviceHub.sessions.value.values
            .firstOrNull { it.adapterId == BrilliantSoleWristbandWearableAdapter.ADAPTER_ID && it.id.raw == mac }
            ?.id
    }

    val WearableService.glassesBleClient: OmiGlassesBleClientApi?
    get() = deviceHub.sessions.value.values
        .filterIsInstance<com.wearmux.android.integration.adapters.devices.omi.OmiGlassesWearableSession>()
        .firstOrNull()?.client

    val wristbandBleClient: BrilliantSoleWristbandBleClientApi?
    get() = currentWristbandClient()

val glassesBleClient: OmiGlassesBleClientApi?
    get() = currentGlassesClient()

    internal fun sendGlassesCommand(command: WearableCommand, label: String, onAccepted: (() -> Unit)? = null) {
        val id = currentGlassesSessionId() ?: run { appendLog("Omi: no active session for $label"); return }
        sendWearableCommand(id, command, label, "Omi", onAccepted)
    }

    internal fun sendWearableCommand(
        id: WearableId, command: WearableCommand, label: String, deviceLabel: String,
        onAccepted: (() -> Unit)? = null,
    ) {
        serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
            when (val result = deviceHub.send(id, command)) {
                CommandResult.Accepted -> onAccepted?.invoke()
                is CommandResult.Rejected -> appendLog("$deviceLabel: command rejected ($label): ${result.reason}")
                is CommandResult.Unsupported -> appendLog("$deviceLabel: command not supported ($label): ${result.capability}")
                is CommandResult.Failed -> appendLog("$deviceLabel: command failed ($label): ${result.cause.message}")
            }
        }
    }

    override fun onCreate() {
        dispatcher.onServicePreSuperOnCreate()
        super.onCreate()
        instance = this

        ForegroundNotification.ensureChannel(this)
        startForeground(NOTIFICATION_ID, ForegroundNotification.build(this))

        bootstrapAdaptersAndHub()
        capabilityScanner = DeviceDiscoveryScanner(this)
        udpServer = UdpServer(UDP_PORT); audioPipeline = AudioPipeline(); imagePipeline = ImagePipeline()
        bootstrapCameraAndMicManagers()
        timeSyncManager = TimeSyncManager(); cloudLatencyReporter = CloudLatencyReporter()
        appendLog("☁ IMU host-inference reporter active")

        wireCoAxialFusion(); imuCoCoSink.start(); bootstrapWatchClient(); bootstrapCrossingZones(); bootstrapSafety()
        connectKwsInternal()
        serviceScope.launch { safetyToggles.uc1.collect { _safetyUc1Enabled.value = it } }
        serviceScope.launch { safetyToggles.uc3.collect { _safetyUc3Enabled.value = it } }
        serviceScope.launch { crossingZoneManager.zones.collect { _crossingZones.value = it } }
        serviceScope.launch { crossingZoneManager.osmStatus.collect { _osmZonesStatus.value = it } }

        val cloudPrefs = getSharedPreferences(ATCLL_PREFS, Context.MODE_PRIVATE)
        bootstrapAtcllAndTelemetry(cloudPrefs)
        // InferenceManager tem de existir antes de wireConnectivityAndAtcllLoops/
        // wireSafetyVisionLoops, que avaliam o safetyLoopsBuilder (usa-o).
        glassesInferenceManager = InferenceManager(this, csvWriter = latencyCsvWriter).also {
            it.setMode(_glassesInferenceMode.value)
            it.setCloudUrl(_glassesInferenceCloudUrl.value)
            it.setCloudUrl("${_unifiedServerUrl.value}/detect")
        }
        wireConnectivityAndAtcllLoops(); wireSafetyVisionLoops()
        wireWatchActionReactor()
        bootstrapMlClassifiers(cloudPrefs); resetGlassesMicState()

        phoneSensors = PhoneSensorManager(this); pdr = PedestrianDeadReckoning(); routeManager = RouteManager(this)

        wirePhoneSensorsAndPdr()
        startCameraObservers()
        startCameraStreamHealthLoop(); startGlassesConnectedAddressObserver()
        setupWearableLegacyBridge(); startAndWireUdpServer()
        nsdRegistration.register(); startDiagnosticsAndStatsLoops()

        Log.d(TAG, "WearableService created")
    }


    internal val telemetryPayloadBuilder by lazy {
        com.wearmux.android.integration.consumer.TelemetryPayloadBuilder(crossingZoneTracker) {
            com.wearmux.android.integration.consumer.TelemetryPayloadBuilder.Snapshot(
                _phoneAccel.value, _phoneGps.value, _pdrPosition.value, _crossingZones.value,
                _glassesState.value, _wristbandState.value, _watchState.value, _cyclistMode.value.name,
                _latestGlassesImu.value, coAxialImuFusion.lastFusedSourceCount,
                if (::safetyDiagnostics.isInitialized) safetyDiagnostics.headSpreadDeg() else null,
            )
        }
    }
    internal fun BleDeviceState.isOnlineBle() = this == BleDeviceState.READY || this == BleDeviceState.CONNECTED

    internal fun wirePhoneSensorsAndPdr() = com.wearmux.android.integration.modules.context.PhoneSensorsAndPdrWiring(
        scope = serviceScope,
        phoneSensors = phoneSensors, pdr = pdr, routeManager = routeManager, cyclistDetector = cyclistDetector,
        coAxialImuFusion = coAxialImuFusion,
        phoneAccel = _phoneAccel, phoneGps = _phoneGps, pdrPosition = _pdrPosition, pdrStepCount = _pdrStepCount,
        savedRoutes = _savedRoutes, activeRoute = _activeRoute, routeRecording = _routeRecording,
        routeRecordingWaypointCount = _routeRecordingWaypointCount, routeRecordingWaypoints = _routeRecordingWaypoints,
        latestImuSamples = _latestImuSamples, cyclistMode = _cyclistMode, imuSampleTotalCounter = imuSampleTotalCounter,
        routeImuOnly = { routeImuOnly }, waitingForAnchorFix = { waitingForAnchorFix },
        onAnchor = { lat, lon -> routeRecording.consumeAnchor(lat, lon) },
        uc1_4Enabled = { _safetyUc1_4Enabled.value },
        phoneImuStream = _phoneImuStream,
    ).start()

    internal fun startCameraObservers() = com.wearmux.android.integration.modules.camera.CameraObserversWiring(
        scope = serviceScope, bleCameraPipeline = bleCameraPipeline, imagePipeline = imagePipeline,
        inferenceManager = glassesInferenceManager,
        latestCameraBitmap = _latestCameraBitmap, latestBitmap = _latestBitmap,
        isStreaming = _isStreaming, streamFps = _streamFps, streamFrameCount = _streamFrameCount,
        streamFpsTimestamps = streamFpsTimestamps, lastFrameTimestampMs = _lastFrameTimestampMs,
        inferenceMode = _glassesInferenceMode,
        latestCameraJpeg = { latestCameraJpeg },
        latestCameraJpegAtMs = { latestCameraJpegAtMs },
        onDetections = { d, t -> latestYoloDetections = d; latestYoloDetectionsMs = t },
        publishCapturedPhoto = ::publishCapturedPhoto,
    ).start()

    internal fun startDiagnosticsAndStatsLoops() = com.wearmux.android.integration.diagnostics.DiagnosticsLoopRunner(
        scope = serviceScope, safetyDiagnostics = safetyDiagnostics, imuSampleTotalCounter = imuSampleTotalCounter,
        headRotationSpreadDeg = _headRotationSpreadDeg, motionPeakCount = _motionPeakCount,
        decelerationRatio = _decelerationRatio, imuRateHz = _imuRateHz, stats = _stats,
        udpServer = udpServer, audioPipeline = audioPipeline, imagePipeline = imagePipeline,
        bleCameraPipeline = bleCameraPipeline, timeSyncManager = timeSyncManager,
        udpStatus = { wifiUdpRecovery.activeUdpManager?.status?.value?.toString() },
    ).start()


    internal val safetyLoopsBuilder by lazy {
        com.wearmux.android.integration.safety.SafetyLoopsBuilder(
            scope = serviceScope, atcllClient = atcllClient, atcllAlerts = atcllAlerts,
            watchClient = watchClient, intentionEvaluator = intentionEvaluator,
            crossingZoneManager = crossingZoneManager, safetyEventBus = safetyEventBus,
            glassesInferenceManager = glassesInferenceManager, depthManager = depthManager,
            vehicleApproachEvaluator = vehicleApproachEvaluator, cyclistVehicleAlert = cyclistVehicleAlert,
            ambientSoundClassifier = ambientSoundClassifier, conversationTranscriber = conversationTranscriber,
            visualAssistantEvaluator = visualAssistantEvaluator, ttsEngine = ttsEngine,
            flows = com.wearmux.android.integration.safety.SafetyLoopsBuilder.Flows(
                _glassesState, _wristbandState, _watchState, _phoneGps,
                _pedestrianDecision, _lastRecognizedText, _speechSegments,
                _vehicleApproachDecision, _cyclistMode,
            ),
            callbacks = com.wearmux.android.integration.safety.SafetyLoopsBuilder.Callbacks(
                // Os alertas vibram todas as pulseiras ligadas.
                sendStopVibration = { currentWristbandClients().forEach { it.sendStopAlertVibration() } },
                sendGoVibration = { currentWristbandClients().forEach { it.sendGoAlertVibration() } },
                sendWaveformVibration = { a -> runCatching { currentWristbandClients().forEach { it.sendWaveformVibration(a, durationMs = 250, locationBitmask = 0x03) } } },
                latestJpeg = { latestCameraJpeg }, latestJpegAtMs = { latestCameraJpegAtMs },
                latestBitmap = { _latestCameraBitmap.value },
                frameProvider = {
                    when (cameraSource.value) {
                        CameraSource.PHONE -> phoneCameraBitmap.value
                        CameraSource.GLASSES -> latestCameraBitmap.value
                    }
                },
                frameObservedAtMs = {
                    when (cameraSource.value) {
                        CameraSource.PHONE -> phoneCameraBitmapAtMs
                        CameraSource.GLASSES -> latestCameraJpegAtMs
                    }
                },
                onDetections = { latestYoloDetections = it; latestYoloDetectionsMs = timestamper.now() },
                cloudUrlProvider = { glassesInferenceManager.cloudUrl.value },
            ),
            gates = com.wearmux.android.integration.safety.SafetyLoopsBuilder.Gates(
                { _safetyUc1_2Enabled.value }, { _safetyUc1_4StrictEnabled.value },
                { _safetyUc2Enabled.value }, { _safetyUc3IncomingEnabled.value },
                { _safetyUc4_3Enabled.value }, { _safetyUc4_5Enabled.value },
            ),
            appendLog = ::appendLog, appendSafetyLog = ::appendSafetyLog, notifyDeviceLost = ::notifyDeviceLost,
        )
    }
    internal fun wireConnectivityAndAtcllLoops() = safetyLoopsBuilder.wireConnectivityAndAtcll()
    internal fun wireSafetyVisionLoops() = safetyLoopsBuilder.wireVision()


    internal fun wireWatchActionReactor() = com.wearmux.android.integration.modules.wearos.WatchActionRouter(
        scope = serviceScope, watch = watchClient,
        startPhoneSensors = { if (!_phoneSensorsActive.value) { phoneSensors.startAll(); _phoneSensorsActive.value = true } },
        stopPhoneSensors = { phoneSensors.stopAll(); _phoneSensorsActive.value = false },
        startAutoConnect = ::startAutoConnectFlow,
        appendLog = ::appendLog,
    ).start()



    internal val glassesMicStateMachine by lazy {
        com.wearmux.android.integration.modules.microphone.GlassesMicStateMachine(
            _glassesMicStreaming, _glassesMicStatusText, _glassesMicState, _glassesMicDataText, _audioRecordingActive,
        )
    }
    internal val glassesCameraStateMachine by lazy {
        com.wearmux.android.integration.modules.camera.GlassesCameraStateMachine(
            _cameraStatus, _glassesCameraState, glassesCameraManager::onCameraStatusChanged,
        )
    }

    internal val mlProcessingCoordinator by lazy {
        com.wearmux.android.integration.ml.MlProcessingCoordinator(
            serviceScope, { wristbandBleClient ?: throw IllegalStateException("Wristband not connected") }, { serverClassifier },
            { wristbandSensorRateAppliedMs = it }, ::updateWristbandTrafficProfile, ::appendLog,
        )
    }


    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        dispatcher.onServicePreSuperOnStart()
        routeIntent(intent)
        return START_STICKY
    }

    internal val deviceLossNotifier by lazy {
        com.wearmux.android.integration.safety.DeviceLossNotifier(this, watchClient, safetyEventBus, ::appendLog, ::appendSafetyLog)
    }
    internal fun notifyDeviceLost(deviceName: String) = deviceLossNotifier.notifyLost(deviceName)
    internal fun startGlassesPoseReporter(baseUrl: String) = glassesPoseReporter.start(baseUrl)


    fun getLocalIp(): String = com.wearmux.android.integration.network.NetworkInterfaceUtils.localIpv4() ?: "N/A"
}
