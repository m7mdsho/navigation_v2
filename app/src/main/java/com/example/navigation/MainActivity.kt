package com.example.navigation

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.example.navigation.ui.theme.NavigationTheme
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.MapView
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.LatLng as GmsLatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.PolylineOptions
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * TTS wrapper (FR-03). Urgent messages interrupt whatever is speaking;
 * routine navigation cues are queued so they never cut off an urgent alert (UC-06 Alt 5a).
 */
class VoiceGuide(context: Context) {
    private var tts: TextToSpeech? = null

    @Volatile
    private var ready = false

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale.US)
                ready = res != TextToSpeech.LANG_MISSING_DATA &&
                        res != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }
    }

    fun speak(message: String, urgent: Boolean = false) {
        if (!ready) return
        val mode = if (urgent) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        tts?.speak(message, mode, null, "nav_${System.nanoTime()}")
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            NavigationTheme {
                NavigationScreen()
            }
        }
    }
}

private fun startNavService(context: Context) {
    try {
        ContextCompat.startForegroundService(
            context,
            Intent(context, NavigationService::class.java)
        )
    } catch (_: Exception) {
        // Never crash the app if the system refuses to start the service (FR-15 / NFR-03).
    }
}

private fun stopNavService(context: Context) {
    try {
        context.stopService(Intent(context, NavigationService::class.java))
    } catch (_: Exception) {
        // Ignore: service was not running.
    }
}

private fun findLifecycleOwner(context: Context): LifecycleOwner? {
    var current: Context? = context
    while (current is ContextWrapper) {
        if (current is LifecycleOwner) return current
        current = current.baseContext
    }
    return current as? LifecycleOwner
}

@Composable
fun EmbeddedGoogleMap(
    destination: DestinationCandidate,
    currentLocation: LatLng?,
    routePoints: List<LatLng>,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val mapView = remember {
        MapView(context).apply {
            onCreate(null)
        }
    }
    val googleMapState = remember { mutableStateOf<GoogleMap?>(null) }
    val cameraMovedForPoint = remember { mutableStateOf<LatLng?>(null) }
    val cameraFittedForRoute = remember { mutableStateOf(false) }

    val lifecycleOwner = remember(context) { findLifecycleOwner(context) }

    DisposableEffect(mapView, lifecycleOwner) {
        val lifecycle = lifecycleOwner?.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                else -> Unit
            }
        }
        if (lifecycle != null) {
            lifecycle.addObserver(observer)
        } else {
            mapView.onStart()
            mapView.onResume()
        }

        mapView.getMapAsync { map ->
            map.uiSettings.isZoomControlsEnabled = true
            map.uiSettings.isCompassEnabled = true
            googleMapState.value = map
        }

        onDispose {
            lifecycle?.removeObserver(observer)
            mapView.onPause()
            mapView.onStop()
            mapView.onDestroy()
        }
    }

    LaunchedEffect(destination.point) {
        cameraMovedForPoint.value = null
        cameraFittedForRoute.value = false
    }

    LaunchedEffect(googleMapState.value, destination, currentLocation, routePoints) {
        val map = googleMapState.value ?: return@LaunchedEffect
        map.clear()

        val destGms = GmsLatLng(destination.point.lat, destination.point.lng)
        map.addMarker(
            MarkerOptions()
                .position(destGms)
                .title(destination.name)
        )

        currentLocation?.let { loc ->
            map.addMarker(
                MarkerOptions()
                    .position(GmsLatLng(loc.lat, loc.lng))
                    .title("Current location")
                    .icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_AZURE))
            )
        }

        if (routePoints.size >= 2) {
            val gmsPoints = routePoints.map { GmsLatLng(it.lat, it.lng) }
            map.addPolyline(
                PolylineOptions()
                    .addAll(gmsPoints)
                    .width(12f)
                    .color(AndroidColor.rgb(26, 115, 232))
                    .geodesic(true)
            )

            if (!cameraFittedForRoute.value) {
                val boundsBuilder = LatLngBounds.Builder()
                gmsPoints.forEach { boundsBuilder.include(it) }
                boundsBuilder.include(destGms)
                currentLocation?.let { boundsBuilder.include(GmsLatLng(it.lat, it.lng)) }
                try {
                    map.animateCamera(CameraUpdateFactory.newLatLngBounds(boundsBuilder.build(), 100))
                    cameraFittedForRoute.value = true
                } catch (_: Exception) {
                    map.moveCamera(CameraUpdateFactory.newLatLngZoom(destGms, 15f))
                }
            }
        } else if (cameraMovedForPoint.value != destination.point) {
            map.moveCamera(CameraUpdateFactory.newLatLngZoom(destGms, 15f))
            cameraMovedForPoint.value = destination.point
        }
    }

    AndroidView(
        factory = { mapView },
        modifier = modifier
    )
}

@Composable
fun NavigationScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var destinationQuery by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var candidate by remember { mutableStateOf<DestinationCandidate?>(null) }
    var confirmedDestination by remember { mutableStateOf<DestinationCandidate?>(null) }
    var routePoints by remember { mutableStateOf<List<LatLng>>(emptyList()) }
    var isNavigating by remember { mutableStateOf(false) }
    var retryKind by remember { mutableStateOf<RetryKind?>(null) }
    var currentLocation by remember { mutableStateOf<LatLng?>(null) }
    var locateAfterPermission by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("Ready") }
    var lastSpoken by remember { mutableStateOf("-") }

    val voice = remember { VoiceGuide(context) }

    val navController = remember {
        NavigationController(
            context = context,
            onSpeak = { message, urgent ->
                lastSpoken = message
                voice.speak(message, urgent)
            },
            onStateChanged = { active, status ->
                isNavigating = active
                statusText = status
                if (active) startNavService(context) else stopNavService(context)
            },
            onRetryChanged = { kind -> retryKind = kind },
            onLocationUpdate = { point -> currentLocation = point },
            onRouteUpdated = { points -> routePoints = points },
            googleMapsApiKey = BuildConfig.MAPS_API_KEY
        )
    }

    // Android 13+: notification permission for the foreground-service notification.
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Navigation works even if the notification is not shown. */ }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // FINE + COARSE are requested together (Android 12+ lets the user pick "approximate" only).
    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
            if (locateAfterPermission) {
                locateAfterPermission = false
                navController.showCurrentLocation()
            }
            candidate?.let {
                confirmedDestination = it
                routePoints = emptyList()
                navController.startNavigation(it)
                candidate = null
            }
        } else {
            locateAfterPermission = false
            val msg = "Precise location permission is required. Please allow location access."
            statusText = msg
            lastSpoken = msg
            voice.speak(msg, urgent = true)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            navController.release()
            stopNavService(context)
            voice.shutdown()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = if (confirmedDestination == null) Arrangement.Center else Arrangement.Top,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "VisionAssist — Navigation",
            style = MaterialTheme.typography.headlineSmall
        )

        Spacer(Modifier.height(12.dp))

        // 0. Current location (FR-06): one-shot button, then live updates while navigating
        Button(
            onClick = {
                val granted = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED

                if (granted) {
                    navController.showCurrentLocation()
                } else {
                    locateAfterPermission = true
                    locationPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Show My Location")
        }

        Spacer(Modifier.height(6.dp))
        Text(
            text = currentLocation?.let {
                "Location: ${String.format(Locale.US, "%.6f", it.lat)}, " +
                        String.format(Locale.US, "%.6f", it.lng)
            } ?: "Location: -",
            style = MaterialTheme.typography.bodyMedium
        )

        Spacer(Modifier.height(12.dp))

        // 1. Destination Input (UC-02)
        OutlinedTextField(
            value = destinationQuery,
            onValueChange = { destinationQuery = it },
            label = { Text("Destination") },
            placeholder = { Text("مثال: جامعة اليرموك") },
            singleLine = true,
            enabled = !isNavigating && !searching,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(8.dp))

        Button(
            enabled = !isNavigating && !searching,
            onClick = {
                scope.launch {
                    searching = true
                    confirmedDestination = null
                    routePoints = emptyList()
                    candidate = navController.searchDestination(destinationQuery)
                    searching = false
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (searching) "Searching..." else "Search Destination")
        }

        // 2. Destination Confirmation (UC-03)
        candidate?.let { dest ->
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Confirm: ${dest.name}?",
                style = MaterialTheme.typography.titleMedium
            )

            val distText = currentLocation?.let { loc ->
                val km = distanceMeters(loc, dest.point) / 1000.0
                " • ${String.format(Locale.US, "%.1f", km)} km"
            }.orEmpty()

            if (dest.address.isNotBlank() || distText.isNotBlank()) {
                Text(
                    text = "${dest.address}$distText",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Button(
                    onClick = {
                        val granted = ContextCompat.checkSelfPermission(
                            context, Manifest.permission.ACCESS_FINE_LOCATION
                        ) == PackageManager.PERMISSION_GRANTED

                        if (granted) {
                            confirmedDestination = dest
                            routePoints = emptyList()
                            navController.startNavigation(dest)
                            candidate = null
                        } else {
                            locationPermissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION
                                )
                            )
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Yes")
                }

                OutlinedButton(
                    onClick = {
                        candidate = null
                        confirmedDestination = null
                        routePoints = emptyList()
                        destinationQuery = ""
                        navController.rejectDestination()
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("No")
                }
            }
        }

        // 3. Retry / Stop after a recoverable failure (UC-04, UC-05)
        retryKind?.let { kind ->
            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Button(
                    onClick = {
                        when (kind) {
                            RetryKind.SEARCH -> scope.launch {
                                searching = true
                                candidate = navController.searchDestination(destinationQuery)
                                searching = false
                            }
                            RetryKind.NAVIGATION -> navController.retryNavigation()
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Retry")
                }

                OutlinedButton(
                    onClick = {
                        candidate = null
                        confirmedDestination = null
                        routePoints = emptyList()
                        navController.stopNavigation()
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Stop")
                }
            }
        }

        // 4. Active Navigation Controls (FR-02 & UC-09)
        if (isNavigating) {
            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = { navController.repeatLastInstruction() },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Repeat")
                }

                Button(
                    onClick = {
                        candidate = null
                        confirmedDestination = null
                        routePoints = emptyList()
                        navController.stopNavigation()
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Stop")
                }
            }
        }

        // 5. Embedded Google Map shown after confirming the destination
        confirmedDestination?.let { dest ->
            Spacer(Modifier.height(12.dp))
            EmbeddedGoogleMap(
                destination = dest,
                currentLocation = currentLocation,
                routePoints = routePoints,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .heightIn(min = 240.dp)
                    .clip(RoundedCornerShape(12.dp))
            )
        }

        Spacer(Modifier.height(12.dp))
        HorizontalDivider()
        Spacer(Modifier.height(8.dp))

        Text("Status: $statusText", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(4.dp))
        Text("Last Spoken: $lastSpoken", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            "Guidance assists but does not guarantee your safety.",
            style = MaterialTheme.typography.bodySmall
        )
    }
}