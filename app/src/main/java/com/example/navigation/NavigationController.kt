package com.example.navigation

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt

data class LatLng(val lat: Double, val lng: Double)

data class DestinationCandidate(
    val name: String,
    val point: LatLng,
    val address: String = ""
)

data class RouteStep(val instruction: String, val point: LatLng)

private data class RouteResult(
    val steps: List<RouteStep>,
    val polyline: List<LatLng>
)

private data class SearchAttempt(
    val query: String,
    val useRestriction: Boolean,
    val latDelta: Double,
    val lngDelta: Double,
    val biasRadiusMeters: Double
)

private data class ScoredCandidate(
    val candidate: DestinationCandidate,
    val score: Double,
    val distanceKm: Double,
    val isStrongMatch: Boolean,
    val isCommercialNoise: Boolean,
    val primaryType: String
)

/** What the user can retry after a recoverable failure ("Say retry or stop"). */
enum class RetryKind { SEARCH, NAVIGATION }

const val ARRIVAL_METERS = 8.0
const val NEAR_REMINDER_METERS = 25.0

/** FR-08: steps = round(meters / 0.75). */
fun metersToSteps(meters: Double): Int {
    return (meters / 0.75).roundToInt().coerceAtLeast(1)
}

fun distanceMeters(a: LatLng, b: LatLng): Double {
    val result = FloatArray(1)
    Location.distanceBetween(a.lat, a.lng, b.lat, b.lng, result)
    return result[0].toDouble()
}

/**
 * NavigationEngine: manages step-by-step walking progression and distance-to-steps cues (FR-08, FR-09).
 */
class NavigationEngine(
    private val steps: List<RouteStep>,
    private val speak: (String) -> Unit
) {
    private var index = 0
    private var announced = false
    private var nearReminded = false
    var lastSpokenInstruction: String? = null
        private set
    var finished = false
        private set

    private fun emit(msg: String) {
        lastSpokenInstruction = msg
        speak(msg)
    }

    fun onLocation(current: LatLng) {
        if (finished) return

        val step = steps[index]
        val distance = distanceMeters(current, step.point)

        if (distance > ARRIVAL_METERS) {
            if (!announced) {
                emit("In ${metersToSteps(distance)} steps, ${step.instruction}")
                announced = true
                if (distance <= NEAR_REMINDER_METERS) nearReminded = true
            } else if (!nearReminded && distance <= NEAR_REMINDER_METERS) {
                emit("In ${metersToSteps(distance)} steps, ${step.instruction}")
                nearReminded = true
            }
            return
        }

        if (index == steps.lastIndex) {
            emit("You have arrived to your destination")
            finished = true
            return
        }

        index += 1
        val next = steps[index]
        val nextDistance = distanceMeters(current, next.point)
        emit(
            "${step.instruction.replaceFirstChar { it.uppercase() }} now. " +
                    "Then in ${metersToSteps(nextDistance)} steps, ${next.instruction}"
        )
        announced = true
        nearReminded = nextDistance <= NEAR_REMINDER_METERS
    }
}

/**
 * NavigationController: clean public API for the Navigation Module (VisionAssist with AI).
 * Methods exposed for Voice / System integration:
 *  - searchDestination(query)           -> UC-02 / FR-04 (Google Places API New, landmark & proximity-aware Arabic search)
 *  - startNavigation(destination)       -> UC-03 / UC-04 / UC-05 / UC-06 (Google Routes API v2)
 *  - rejectDestination()                -> UC-03 (Alt 4a)
 *  - repeatLastInstruction()            -> FR-02
 *  - retryNavigation()                  -> UC-04 / UC-05 ("Say retry")
 *  - stopNavigation()                   -> UC-09 / FR-14
 */
class NavigationController(
    context: Context,
    private val onSpeak: (message: String, isUrgent: Boolean) -> Unit,
    private val onStateChanged: ((isNavigating: Boolean, status: String) -> Unit)? = null,
    private val onRetryChanged: ((RetryKind?) -> Unit)? = null,
    private val onLocationUpdate: ((LatLng) -> Unit)? = null,
    private val onRouteUpdated: ((List<LatLng>) -> Unit)? = null,
    private val googleMapsApiKey: String = ""
) {
    companion object {
        private const val TAG = "NavigationController"
        private const val PLACES_SEARCH_URL = "https://places.googleapis.com/v1/places:searchText"
        private const val ROUTES_URL = "https://routes.googleapis.com/directions/v2:computeRoutes"
        private const val PLACES_FIELD_MASK =
            "places.displayName,places.location,places.formattedAddress,places.primaryType,places.types"
        private const val ROUTES_FIELD_MASK =
            "routes.polyline.encodedPolyline,routes.legs.steps.navigationInstruction,routes.legs.steps.startLocation,routes.legs.steps.endLocation,routes.legs.steps.distanceMeters"

        // Fallback search anchor if GPS is unavailable or outside Jordan.
        private val IRBID_CENTER = LatLng(32.5568, 35.8469)

        // Tight local box (~8.3 km): covers Irbid city and Yarmouk University while excluding JUST.
        private const val TIGHT_LAT_DELTA = 0.075
        private const val TIGHT_LNG_DELTA = 0.090

        // Wider governorate box (~24 km): covers JUST, Ramtha, Al-Husn, Umm Qais, etc.
        private const val WIDE_LAT_DELTA = 0.220
        private const val WIDE_LNG_DELTA = 0.260
    }

    private val context: Context = context.applicationContext
    private val client: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(this.context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var activeEngine: NavigationEngine? = null
    private var activeJob: Job? = null
    private var gpsWatchdogJob: Job? = null
    private var lastGpsFixTimeMs: Long = 0L
    private var lastKnownPoint: LatLng? = null
    private var lastAnnouncement: String = "No active navigation instruction."
    private var lastDestination: DestinationCandidate? = null

    var isNavigating: Boolean = false
        private set
    var pendingDestination: DestinationCandidate? = null
        private set
    var pendingRetry: RetryKind? = null
        private set

    private val leadingPrefixRegex = Regex(
        pattern = "^(?:" +
                "(?:لو سمحت|من فضلك)\\s+|" +
                "(?:[أإآا]نا\\s+)?بدي\\s+[أإآا]روح\\s+(?:(?:عل[ىي]|ع|[أإآا]ل[ىي]|لـ|ل)\\s+)?|" +
                "(?:حابب?|حاب)\\s+[أإآا]روح\\s+(?:(?:عل[ىي]|ع|[أإآا]ل[ىي]|لـ|ل)\\s+)?|" +
                "(?:[أإآا]ريد\\s+(?:[أإآا]ن\\s+)?[أإآا]ذهب|[أإآا]ذهب)\\s+(?:(?:[أإآا]ل[ىي]|عل[ىي]|ع)\\s+)?|" +
                "(?:ودّ?يني|خذني|خدني|وصّ?لني|دلّ?ني)\\s+(?:(?:عل[ىي]|ع|[أإآا]ل[ىي]|لـ|ل)\\s+)?|" +
                "روح\\s+(?:عل[ىي]|ع)\\s+|" +
                "(?:[أإآا]بحث(?:لي)?\\s+عن|دور(?:لي)?\\s+عل[ىي]|وين)\\s+|" +
                "(?:please\\s+)?(?:i\\s+want\\s+to\\s+go\\s+to|i\\s+would\\s+like\\s+to\\s+go\\s+to|" +
                "take\\s+me\\s+to|navigate\\s+(?:me\\s+)?to|directions\\s+to|route\\s+to|go\\s+to|find(?:\\s+me)?)\\s+" +
                ")+",
        option = RegexOption.IGNORE_CASE
    )

    // Matches explicit city targeting like "في عمان" or "بالزرقاء" without catching "مجمع عمان" or "شارع عمان".
    private val explicitOtherCityRegex = Regex(
        "(?:^|\\s)(?:في\\s+|بـ\\s*|ب)(?:عمان|الزرقاء|العقبه|جرش|عجلون|المفرق|السلط|مادبا|الكرك|الطفيله|معان|البتراء|البترا|amman|zarqa|aqaba|jerash|ajloun|mafraq|salt|madaba|karak)(?:\\s|$)",
        RegexOption.IGNORE_CASE
    )

    private val exactOtherCityNames = setOf(
        "عمان", "الزرقاء", "العقبه", "عقبه", "جرش", "عجلون", "المفرق",
        "السلط", "مادبا", "الكرك", "الطفيله", "معان", "البتراء", "البترا",
        "البحر الميت", "مطار الملكه علياء",
        "amman", "zarqa", "aqaba", "jerash", "ajloun", "mafraq",
        "salt", "madaba", "karak", "petra", "dead sea"
    )

    // Outer Irbid-governorate landmarks that should skip the tight 8 km city box.
    private val explicitWiderIrbidRegex = Regex(
        "(?:التكنولوجيا|تكنولوجيا|التكنو|تكنو|الرمثا|المؤسس|ام قيس|المزار|دير ابي سعيد|بني كنانه|just|ramtha|umm qais)",
        RegexOption.IGNORE_CASE
    )

    private val stopWords = setOf("في", "من", "على", "علي", "عن", "الى", "الي", "قرب", "عند")
    private val cityFilterTokens = setOf("اربد", "الاردن", "irbid", "jordan")

    // Normalized keywords indicating the user asked for a geographic feature or public landmark.
    private val landmarkQueryKeywords = setOf(
        "دوار", "ميدان", "تقاطع", "اشاره", "شارع", "طريق", "جسر", "نفق", "ساحه",
        "حي", "منطقه", "مجمع", "حديقه", "منتزه", "مسجد", "جامع", "كنيسه",
        "جامعه", "كليه", "مدرسه", "مستشفي", "عياده", "وزاره", "بلديه",
        "محافظه", "مخفر", "ملعب", "دائره", "متحف",
        "roundabout", "circle", "square", "street", "road", "intersection",
        "bridge", "tunnel", "plaza", "park", "mosque", "church", "hospital",
        "university", "college", "school", "stadium", "museum"
    )

    // Normalized keywords indicating commercial businesses/shops.
    private val commercialKeywords = setOf(
        "محل", "محلات", "متجر", "معرض", "شركه", "مكتب",
        "خلويات", "خلوي", "موبايل", "موبايلات", "اتصالات", "تلفون", "تلفونات",
        "تليفون", "هاتف", "هواتف", "فون", "اكسسوارات", "كمبيوتر", "لابتوب",
        "مطعم", "مطاعم", "كوفي", "كافيه", "مقهي", "شاورما", "فلافل", "بوفيه",
        "حلويات", "مخبز", "فرن", "ملحمه", "سوبرماركت", "ماركت", "بقاله", "دكان", "مول",
        "صيدليه", "صالون", "حلاق", "ملابس", "البسه", "احذيه", "مجوهرات",
        "عطور", "تجميل", "صيانه", "غسيل", "ميكانيك", "كهربجي", "بنجرجي", "كراج",
        "بنك", "صراف", "مصرف", "صرافه", "فندق", "شقق", "مفروشه", "عقارات",
        "تامين", "سياحه", "سفر", "مصبغه", "قرطاسيه", "مكتبه", "اثاث", "مفروشات",
        "هدايا", "زهور",
        "store", "shop", "mobile", "phone", "cell", "telecom", "restaurant",
        "cafe", "coffee", "bakery", "pharmacy", "supermarket", "market", "mall",
        "salon", "barber", "bank", "atm", "hotel", "gym", "repair"
    )

    private val commercialPlaceTypes = setOf(
        "store", "shopping_mall", "department_store", "supermarket", "market",
        "grocery_store", "convenience_store", "electronics_store", "cell_phone_store",
        "restaurant", "cafe", "coffee_shop", "bakery", "bar", "fast_food_restaurant",
        "meal_delivery", "meal_takeaway", "ice_cream_shop", "sandwich_shop", "pizza_restaurant",
        "pharmacy", "drugstore", "bank", "atm", "insurance_agency", "accounting",
        "real_estate_agency", "travel_agency", "lawyer", "car_repair", "car_wash",
        "car_dealer", "car_rental", "gas_station", "hair_care", "barber_shop",
        "beauty_salon", "spa", "gym", "laundry", "dry_cleaning", "locksmith",
        "plumber", "electrician", "painter", "roofing_contractor", "lodging",
        "telecommunications_service_provider", "courier_service", "post_office",
        "florist", "wholesaler", "manufacturer", "corporate_office", "business_center"
    )

    private val landmarkPlaceTypes = setOf(
        "route", "intersection", "street_address", "political", "locality",
        "sublocality", "sublocality_level_1", "sublocality_level_2",
        "neighborhood", "colloquial_area", "plaza", "town_square",
        "tourist_attraction", "historical_landmark", "monument", "sculpture",
        "park", "national_park", "transit_station", "bus_station", "bus_stop",
        "university", "school", "college", "hospital", "mosque", "church",
        "place_of_worship", "city_hall", "government_office", "courthouse",
        "police", "fire_station", "library", "stadium", "museum", "cultural_center"
    )

    // Keep minUpdateDistanceMeters = 0f so periodic updates keep arriving while standing still.
    private val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
        .setMinUpdateDistanceMeters(0f)
        .build()

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            lastGpsFixTimeMs = System.currentTimeMillis()
            val point = LatLng(loc.latitude, loc.longitude)
            lastKnownPoint = point
            onLocationUpdate?.invoke(point)

            activeEngine?.let { engine ->
                engine.onLocation(point)
                if (engine.finished) {
                    finishSession("Arrived at destination")
                }
            }
        }
    }

    private fun announce(message: String, isUrgent: Boolean = false) {
        lastAnnouncement = message
        onSpeak(message, isUrgent)
    }

    private fun setRetry(kind: RetryKind?) {
        pendingRetry = kind
        onRetryChanged?.invoke(kind)
    }

    private fun hasInternet(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun isNonTransientHttpError(errMsg: String): Boolean {
        return Regex("^HTTP 40[0134]:").containsMatchIn(errMsg)
    }

    private fun isInsideJordan(point: LatLng): Boolean {
        return point.lat in 29.1..33.4 && point.lng in 34.9..39.4
    }

    private fun extractPlaceQuery(raw: String): String {
        var text = raw.trim()
            .replace(Regex("\\s+"), " ")
            .replace(Regex("[.,!?؟،؛]+$"), "")
            .trim()
        text = text.replace(leadingPrefixRegex, "").trim()
        text = text.replace(
            Regex("\\s+(?:please|لو سمحت|من فضلك|الآن|هسا)$", RegexOption.IGNORE_CASE),
            ""
        ).trim()
        return text
    }

    private fun normalizeArabic(text: String): String = text
        .replace(Regex("[\\u064B-\\u065F\\u0670\\u0640]"), "")
        .replace(Regex("[أإآٱ]"), "ا")
        .replace("ى", "ي")
        .replace("ة", "ه")

    private fun normalizeForMatch(text: String): String = normalizeArabic(text)
        .replace("ؤ", "و")
        .replace("ئ", "ي")
        .replace(Regex("[.,!?؟،؛:\\-–—_/()\\[\\]\"']+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .lowercase(Locale.US)

    private fun stripArabicPrefix(token: String): String {
        return when {
            token.startsWith("وال") && token.length >= 5 -> token.removePrefix("وال")
            token.startsWith("بال") && token.length >= 5 -> token.removePrefix("بال")
            token.startsWith("لل") && token.length >= 4 -> token.removePrefix("لل")
            token.startsWith("ال") && token.length >= 4 -> token.removePrefix("ال")
            else -> token
        }
    }

    private fun synonymTokens(token: String): List<String> {
        return when (stripArabicPrefix(token)) {
            "دوار" -> listOf("دوار", "ميدان", "circle", "roundabout")
            "ميدان" -> listOf("ميدان", "دوار", "square", "circle")
            else -> listOf(token)
        }
    }

    private fun tokenMatches(textNorm: String, token: String): Boolean {
        val candidates = synonymTokens(token)
        for (cand in candidates) {
            if (textNorm.contains(cand)) return true
            val stem = stripArabicPrefix(cand)
            if (stem != cand && stem.length >= 3 && textNorm.contains(stem)) return true
        }
        return false
    }

    private fun isCommercialType(type: String): Boolean {
        val t = type.lowercase(Locale.US).trim()
        if (t.isEmpty()) return false
        if (t.endsWith("_store") || t.endsWith("_shop") || t.endsWith("_salon") || t.endsWith("_market")) {
            return true
        }
        return t in commercialPlaceTypes
    }

    private fun isExplicitlyTargetingOtherCity(normalizedQuery: String): Boolean {
        return normalizedQuery in exactOtherCityNames ||
                explicitOtherCityRegex.containsMatchIn(normalizedQuery)
    }

    private suspend fun getSearchAnchor(): LatLng {
        lastKnownPoint?.takeIf { isInsideJordan(it) }?.let { return it }

        val hasPermission = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (hasPermission) {
            val cached = withTimeoutOrNull(1_500L) { getLastKnownLocationOrNull() }
            if (cached != null) {
                val cachedPoint = LatLng(cached.latitude, cached.longitude)
                if (isInsideJordan(cachedPoint)) {
                    lastKnownPoint = cachedPoint
                    onLocationUpdate?.invoke(cachedPoint)
                    Log.d(TAG, "Search anchor (cached GPS): (${cachedPoint.lat}, ${cachedPoint.lng})")
                    return cachedPoint
                }
            }

            val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            if (manager.isLocationEnabled) {
                val fresh = withTimeoutOrNull(4_000L) { getLocationOnce() }
                if (fresh != null) {
                    val freshPoint = LatLng(fresh.latitude, fresh.longitude)
                    if (isInsideJordan(freshPoint)) {
                        lastKnownPoint = freshPoint
                        onLocationUpdate?.invoke(freshPoint)
                        Log.d(TAG, "Search anchor (fresh GPS): (${freshPoint.lat}, ${freshPoint.lng})")
                        return freshPoint
                    }
                }
            }
        }

        Log.d(TAG, "Search anchor (IRBID_CENTER fallback): (${IRBID_CENTER.lat}, ${IRBID_CENTER.lng})")
        return IRBID_CENTER
    }

    private fun buildPlacesRequestBody(query: String, anchor: LatLng, attempt: SearchAttempt): String {
        val body = JSONObject()
            .put("textQuery", query)
            .put("languageCode", "ar")
            .put("regionCode", "JO")
            .put("pageSize", 20)
            .put("rankPreference", "RELEVANCE")

        // Note: Google Places API (New) rejects having both locationRestriction and locationBias together.
        if (attempt.useRestriction) {
            body.put(
                "locationRestriction",
                JSONObject().put(
                    "rectangle",
                    JSONObject()
                        .put(
                            "low",
                            JSONObject()
                                .put("latitude", anchor.lat - attempt.latDelta)
                                .put("longitude", anchor.lng - attempt.lngDelta)
                        )
                        .put(
                            "high",
                            JSONObject()
                                .put("latitude", anchor.lat + attempt.latDelta)
                                .put("longitude", anchor.lng + attempt.lngDelta)
                        )
                )
            )
        } else {
            body.put(
                "locationBias",
                JSONObject().put(
                    "circle",
                    JSONObject()
                        .put(
                            "center",
                            JSONObject()
                                .put("latitude", anchor.lat)
                                .put("longitude", anchor.lng)
                        )
                        .put("radius", attempt.biasRadiusMeters.coerceIn(1_000.0, 50_000.0))
                )
            )
        }

        return body.toString()
    }

    private suspend fun postPlacesWithRetry(bodyJson: String): String? {
        val headers = mapOf(
            "X-Goog-Api-Key" to googleMapsApiKey,
            "X-Goog-FieldMask" to PLACES_FIELD_MASK
        )
        for (attempt in 1..3) {
            val result = postJson(PLACES_SEARCH_URL, bodyJson, headers)
            if (result.isSuccess) return result.getOrNull()
            val errMsg = result.exceptionOrNull()?.message.orEmpty()
            Log.e(TAG, "Places API attempt $attempt failed: $errMsg")

            if (isNonTransientHttpError(errMsg)) {
                break
            }
            if (attempt < 3) {
                announce("Network error. Retrying, attempt ${attempt + 1} of 3.")
                delay(1_000L)
            }
        }
        return null
    }

    private fun parseAndRankPlaces(
        responseJson: String,
        cleanQuery: String,
        anchor: LatLng,
        targetingOtherCity: Boolean
    ): List<ScoredCandidate> {
        val root = JSONObject(responseJson)
        val places = root.optJSONArray("places") ?: return emptyList()
        if (places.length() == 0) return emptyList()

        val queryNorm = normalizeForMatch(cleanQuery)
        val queryTokens = queryNorm
            .split(" ")
            .filter { it.length >= 2 && it !in stopWords }
        val queryStemmedTokens = queryTokens.map { stripArabicPrefix(it) }.toSet()

        val isLandmarkQuery = queryTokens.any { token ->
            token in landmarkQueryKeywords || stripArabicPrefix(token) in landmarkQueryKeywords
        }
        val isCommercialQuery = queryTokens.any { token ->
            token in commercialKeywords || stripArabicPrefix(token) in commercialKeywords
        }

        val scored = mutableListOf<ScoredCandidate>()
        for (i in 0 until places.length()) {
            val item = places.optJSONObject(i) ?: continue
            val locObj = item.optJSONObject("location") ?: continue
            val lat = locObj.optDouble("latitude", Double.NaN)
            val lng = locObj.optDouble("longitude", Double.NaN)
            if (lat.isNaN() || lng.isNaN()) continue

            val fullName = item.optJSONObject("displayName")
                ?.optString("text", "")
                ?.trim()
                .orEmpty()
                .ifEmpty { cleanQuery }

            // Strip separators like "-" so "كلية العلوم - جامعة اليرموك" keeps "اليرموك" within 4 words (NFR-02).
            val shortName = fullName
                .replace(Regex("\\s*[-–—|]\\s*"), " ")
                .split(Regex("\\s+"))
                .filter { it.isNotBlank() }
                .take(4)
                .joinToString(" ")

            val address = item.optString("formattedAddress", "").trim()
            val primaryType = item.optString("primaryType", "").trim()
            val typesArray = item.optJSONArray("types")
            val allTypes = buildList {
                if (primaryType.isNotBlank()) add(primaryType)
                if (typesArray != null) {
                    for (tIdx in 0 until typesArray.length()) {
                        val t = typesArray.optString(tIdx, "").trim()
                        if (t.isNotBlank()) add(t)
                    }
                }
            }

            val point = LatLng(lat, lng)
            val distanceKm = distanceMeters(anchor, point) / 1000.0

            val nameNorm = normalizeForMatch(fullName)
            val addressNorm = normalizeForMatch(address)
            val nameTokens = nameNorm.split(" ").filter { it.isNotBlank() }
            val nameWithoutCity = nameTokens.filter { it !in cityFilterTokens }.joinToString(" ")

            val primaryIsLandmark = primaryType.lowercase(Locale.US) in landmarkPlaceTypes
            val hasLandmarkType = allTypes.any { it.lowercase(Locale.US) in landmarkPlaceTypes }
            val hasCommercialType = !primaryIsLandmark && allTypes.any { isCommercialType(it) }

            val hasUnrequestedCommercialWord = nameTokens.any { token ->
                val stem = stripArabicPrefix(token)
                stem !in queryStemmedTokens &&
                        (token in commercialKeywords || stem in commercialKeywords)
            }

            // Penalize retail/food/service shops when the user asked for a landmark (e.g., roundabout).
            val isCommercialNoise = isLandmarkQuery && !isCommercialQuery &&
                    (hasCommercialType || hasUnrequestedCommercialWord)

            val allTokensInName = queryTokens.isNotEmpty() &&
                    queryTokens.all { tokenMatches(nameNorm, it) }

            val rawNameMatch = queryNorm.isNotEmpty() &&
                    (nameNorm.contains(queryNorm) || allTokensInName)

            val isStrongMatch = rawNameMatch && !isCommercialNoise

            val exactNameMatch = queryNorm.isNotEmpty() &&
                    (nameNorm == queryNorm || nameWithoutCity == queryNorm)
            val startsWithQuery = queryNorm.isNotEmpty() && nameNorm.startsWith(queryNorm)

            val tokenScore = if (queryTokens.isNotEmpty()) {
                var matched = 0.0
                for (token in queryTokens) {
                    when {
                        tokenMatches(nameNorm, token) -> matched += 1.0
                        tokenMatches(addressNorm, token) -> matched += 0.5
                    }
                }
                (matched / queryTokens.size) * 25.0
            } else {
                0.0
            }

            val exactPhraseBonus = if (queryNorm.isNotEmpty() && nameNorm.contains(queryNorm)) 30.0 else 0.0
            val exactNameBonus = if (exactNameMatch) 40.0 else 0.0
            val startsWithBonus = if (startsWithQuery) 15.0 else 0.0
            val landmarkTypeBonus = if (!isCommercialQuery && hasLandmarkType && !isCommercialNoise) 20.0 else 0.0
            val relevanceBonus = (20 - i).coerceAtLeast(0) * 0.6
            val irbidBonus = if (!targetingOtherCity && (addressNorm.contains("اربد") || addressNorm.contains("irbid"))) {
                10.0
            } else {
                0.0
            }

            val extraNonQueryWords = nameTokens.count { token ->
                val stem = stripArabicPrefix(token)
                token !in cityFilterTokens &&
                        stem !in queryStemmedTokens &&
                        token !in stopWords
            }
            val extraWordsPenalty = if (isLandmarkQuery && !isCommercialQuery) {
                (extraNonQueryWords * 4.0).coerceAtMost(20.0)
            } else {
                (extraNonQueryWords * 1.5).coerceAtMost(10.0)
            }
            val notAtStartPenalty = if (!startsWithQuery && queryNorm.isNotEmpty() && isLandmarkQuery && !isCommercialQuery) {
                12.0
            } else {
                0.0
            }

            val commercialPenalty = when {
                isCommercialNoise -> 55.0
                hasUnrequestedCommercialWord && !isCommercialQuery && !exactNameMatch -> 18.0
                else -> 0.0
            }

            val distancePenalty = if (targetingOtherCity) {
                0.0
            } else {
                (distanceKm * 2.5).coerceAtMost(60.0) +
                        if (distanceKm > 35.0) 40.0 else 0.0
            }

            val totalScore = exactPhraseBonus + exactNameBonus + startsWithBonus +
                    tokenScore + landmarkTypeBonus + relevanceBonus + irbidBonus -
                    extraWordsPenalty - notAtStartPenalty - commercialPenalty - distancePenalty

            scored.add(
                ScoredCandidate(
                    candidate = DestinationCandidate(shortName, point, address),
                    score = totalScore,
                    distanceKm = distanceKm,
                    isStrongMatch = isStrongMatch,
                    isCommercialNoise = isCommercialNoise,
                    primaryType = primaryType.ifBlank { "none" }
                )
            )
        }

        val sorted = scored.sortedWith(
            compareByDescending<ScoredCandidate> { it.isStrongMatch }
                .thenBy { it.isCommercialNoise }
                .thenByDescending { it.score }
        )

        sorted.take(5).forEachIndexed { idx, entry ->
            Log.d(
                TAG,
                "Candidate #$idx: '${entry.candidate.name}' | type=${entry.primaryType} | " +
                        "shop=${entry.isCommercialNoise} | ${entry.candidate.address} | " +
                        "${String.format(Locale.US, "%.1f", entry.distanceKm)} km | " +
                        "strong=${entry.isStrongMatch} | score=${String.format(Locale.US, "%.1f", entry.score)}"
            )
        }

        return sorted
    }

    /**
     * FR-02: Repeats the last spoken navigation instruction or prompt.
     */
    fun repeatLastInstruction() {
        val textToRepeat = activeEngine?.lastSpokenInstruction ?: lastAnnouncement
        announce(textToRepeat, isUrgent = false)
    }

    /**
     * UC-03 (Alt 4a): Clears the unconfirmed destination and prompts for a new one.
     */
    fun rejectDestination() {
        pendingDestination = null
        setRetry(null)
        onRouteUpdated?.invoke(emptyList())
        onStateChanged?.invoke(false, "Where would you like to go?")
        announce("Where would you like to go?", isUrgent = false)
    }

    /**
     * UC-02 & FR-04: Understands Arabic or English destination queries via Google Places API (New),
     * checks the tight local area (~8 km) first, deprioritizes shops when searching for landmarks,
     * tries "ميدان" as fallback for "دوار", and returns the best matching destination.
     */
    suspend fun searchDestination(query: String): DestinationCandidate? {
        setRetry(null)

        val cleanQuery = extractPlaceQuery(query)
        if (cleanQuery.isEmpty()) {
            announce("Please say a destination name.")
            return null
        }

        if (googleMapsApiKey.isBlank()) {
            Log.e(TAG, "Google Maps API key is empty.")
            onStateChanged?.invoke(false, "API key missing")
            announce("Navigation API key is missing. Say retry or stop.", isUrgent = true)
            setRetry(RetryKind.SEARCH)
            return null
        }

        onStateChanged?.invoke(false, "Searching destination...")

        if (!hasInternet()) {
            onStateChanged?.invoke(false, "No internet connection")
            announce("No internet connection. Say retry or stop.", isUrgent = true)
            setRetry(RetryKind.SEARCH)
            return null
        }

        val anchor = getSearchAnchor()
        val normQuery = normalizeArabic(cleanQuery)
        val normForMatch = normalizeForMatch(cleanQuery)
        val mentionsIrbid = normForMatch.contains("اربد") || normForMatch.contains("irbid")
        val targetingOtherCity = isExplicitlyTargetingOtherCity(normForMatch)
        val targetingWiderIrbid = explicitWiderIrbidRegex.containsMatchIn(normForMatch)

        val attempts = if (targetingOtherCity) {
            buildList {
                add(SearchAttempt(cleanQuery, false, WIDE_LAT_DELTA, WIDE_LNG_DELTA, 50_000.0))
                if (normQuery != cleanQuery) {
                    add(SearchAttempt(normQuery, false, WIDE_LAT_DELTA, WIDE_LNG_DELTA, 50_000.0))
                }
            }
        } else {
            buildList {
                if (!targetingWiderIrbid) {
                    // Pass 1: Strict ~8 km box around user / Irbid city (ex: YU inside, JUST outside).
                    add(SearchAttempt(cleanQuery, true, TIGHT_LAT_DELTA, TIGHT_LNG_DELTA, 10_000.0))
                }
                // Pass 2: Wider ~24 km Irbid governorate box (covers JUST, Ramtha, outer landmarks).
                add(SearchAttempt(cleanQuery, true, WIDE_LAT_DELTA, WIDE_LNG_DELTA, 25_000.0))
                // Pass 3: Fallback with "إربد" appended and soft bias.
                val fallbackText = when {
                    !mentionsIrbid && normQuery != cleanQuery -> "$normQuery إربد"
                    !mentionsIrbid -> "$cleanQuery إربد"
                    else -> normQuery
                }
                add(SearchAttempt(fallbackText, false, WIDE_LAT_DELTA, WIDE_LNG_DELTA, 45_000.0))
                // Pass 4: In Jordan, roundabouts are often indexed as "ميدان" instead of "دوار".
                if (normForMatch.startsWith("دوار ")) {
                    val midanQuery = cleanQuery.replaceFirst(Regex("^دوار\\s+"), "ميدان ")
                    add(
                        SearchAttempt(
                            query = if (mentionsIrbid) midanQuery else "$midanQuery إربد",
                            useRestriction = false,
                            latDelta = WIDE_LAT_DELTA,
                            lngDelta = WIDE_LNG_DELTA,
                            biasRadiusMeters = 45_000.0
                        )
                    )
                }
            }
        }

        var bestOverall: ScoredCandidate? = null
        for ((idx, attempt) in attempts.withIndex()) {
            Log.d(
                TAG,
                "Search attempt #${idx + 1}: query='${attempt.query}', restricted=${attempt.useRestriction}, " +
                        "box=(${attempt.latDelta}, ${attempt.lngDelta})"
            )
            val bodyJson = buildPlacesRequestBody(attempt.query, anchor, attempt)
            val responseJson = postPlacesWithRetry(bodyJson)
            if (responseJson == null) {
                onStateChanged?.invoke(false, "Network error")
                announce("Unable to search destination. Say retry or stop.", isUrgent = true)
                setRetry(RetryKind.SEARCH)
                return null
            }

            val ranked = try {
                parseAndRankPlaces(responseJson, cleanQuery, anchor, targetingOtherCity)
            } catch (e: Exception) {
                Log.e(TAG, "Places parse error: ${e.message}")
                onStateChanged?.invoke(false, "Error reading destination")
                announce("Error reading destination data. Please try again.")
                return null
            }

            val top = ranked.firstOrNull()
            if (top != null) {
                val shouldReplace = bestOverall == null ||
                        (top.isStrongMatch && !bestOverall.isStrongMatch) ||
                        (top.isStrongMatch == bestOverall.isStrongMatch &&
                                !top.isCommercialNoise && bestOverall.isCommercialNoise) ||
                        (top.isStrongMatch == bestOverall.isStrongMatch &&
                                top.isCommercialNoise == bestOverall.isCommercialNoise &&
                                top.score > bestOverall.score)
                if (shouldReplace) {
                    bestOverall = top
                }
                if (top.isStrongMatch) {
                    break
                }
            }
        }

        val chosen = bestOverall
        if (chosen == null) {
            onStateChanged?.invoke(false, "Destination not found")
            announce("Destination could not be found. Please specify another place name.")
            return null
        }

        if (chosen.isCommercialNoise) {
            Log.w(
                TAG,
                "Only commercial result matched landmark query '$cleanQuery': '${chosen.candidate.name}' " +
                        "(type=${chosen.primaryType}). Places API may not index this landmark directly."
            )
        }

        val best = chosen.candidate
        pendingDestination = best
        onStateChanged?.invoke(false, "Confirm destination: ${best.name}")
        announce("Destination: ${best.name}. Is this correct? Say Yes or No.")
        return best
    }

    /**
     * UC-03 -> UC-04 -> UC-05 -> UC-06: Confirms destination, gets GPS, builds walking route,
     * publishes polyline for the embedded map, and guides the user step-by-step.
     */
    @SuppressLint("MissingPermission")
    fun startNavigation(destination: DestinationCandidate) {
        stopNavigation(silent = true)
        pendingDestination = null
        lastDestination = destination
        setRetry(null)

        activeJob = scope.launch {
            onStateChanged?.invoke(false, "Acquiring GPS location...")
            val origin = obtainCurrentLocation()
            if (origin == null) {
                onStateChanged?.invoke(false, "GPS unavailable")
                return@launch
            }

            onStateChanged?.invoke(false, "Generating walking route...")
            val route = fetchWalkingRoute(origin, destination.point)
            if (route == null) {
                onStateChanged?.invoke(false, "Route generation failed")
                return@launch
            }

            onRouteUpdated?.invoke(route.polyline)

            setRetry(null)
            val engine = NavigationEngine(route.steps) { msg -> announce(msg, isUrgent = false) }
            activeEngine = engine
            isNavigating = true
            lastGpsFixTimeMs = System.currentTimeMillis()
            onStateChanged?.invoke(true, "Navigating to ${destination.name}")

            engine.onLocation(origin)
            if (engine.finished) {
                finishSession("Arrived at destination")
                return@launch
            }

            client.requestLocationUpdates(locationRequest, locationCallback, Looper.getMainLooper())
            startGpsSignalWatchdog()
        }
    }

    /**
     * UC-04 / UC-05: user said "retry" after a GPS or route failure.
     */
    fun retryNavigation() {
        val destination = lastDestination
        if (destination == null) {
            announce("Nothing to retry.")
            return
        }
        startNavigation(destination)
    }

    /**
     * FR-06: Gets the device's current coordinates once and reports them through onLocationUpdate.
     * While navigating, the same callback keeps firing on every GPS update.
     */
    fun showCurrentLocation() {
        scope.launch {
            val hasPermission = ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasPermission) {
                announce("Location permission is required. Please allow location access.", isUrgent = true)
                return@launch
            }

            val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            if (!manager.isLocationEnabled) {
                announce("GPS is turned off. Please turn on location services.", isUrgent = true)
                return@launch
            }

            val location = withTimeoutOrNull(10_000L) { getLocationOnce() }
            if (location == null) {
                announce("GPS signal unavailable. Please try again.")
            } else {
                val point = LatLng(location.latitude, location.longitude)
                lastKnownPoint = point
                onLocationUpdate?.invoke(point)
            }
        }
    }

    /**
     * UC-09 (FR-14): Stops active navigation and releases GPS tracking immediately.
     * Alt 3a: if there is nothing to stop, says "No active navigation session".
     */
    fun stopNavigation(silent: Boolean = false) {
        val hadSession = isNavigating ||
                pendingDestination != null ||
                pendingRetry != null ||
                activeJob?.isActive == true

        activeJob?.cancel()
        activeJob = null
        gpsWatchdogJob?.cancel()
        gpsWatchdogJob = null
        client.removeLocationUpdates(locationCallback)
        activeEngine = null
        pendingDestination = null
        isNavigating = false
        setRetry(null)

        if (!silent) {
            onRouteUpdated?.invoke(emptyList())
            onStateChanged?.invoke(false, "Navigation stopped")
            announce(
                if (hadSession) "Navigation stopped" else "No active navigation session",
                isUrgent = false
            )
        }
    }

    fun release() {
        stopNavigation(silent = true)
        scope.cancel()
    }

    private suspend fun obtainCurrentLocation(): LatLng? {
        val hasPermission = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            announce("Location permission is required. Please allow location access.", isUrgent = true)
            return null
        }

        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (!manager.isLocationEnabled) {
            announce("GPS is turned off. Please turn on location services.", isUrgent = true)
            return null
        }

        for (attempt in 1..3) {
            val location = withTimeoutOrNull(10_000L) { getLocationOnce() }
            if (location != null) {
                val point = LatLng(location.latitude, location.longitude)
                lastKnownPoint = point
                return point
            }
            if (attempt < 3) {
                announce("GPS signal unavailable. Retrying, attempt ${attempt + 1} of 3.")
            }
        }

        announce("GPS is still unavailable. Say retry or stop.", isUrgent = true)
        setRetry(RetryKind.NAVIGATION)
        return null
    }

    /**
     * FR-07 / UC-05: Generates a walking route and polyline using Google Maps Routes API (v2:computeRoutes).
     */
    private suspend fun fetchWalkingRoute(origin: LatLng, destination: LatLng): RouteResult? {
        if (googleMapsApiKey.isBlank()) {
            Log.e(TAG, "Google Maps API key is empty.")
            announce("Navigation API key is missing. Say retry or stop.", isUrgent = true)
            setRetry(RetryKind.NAVIGATION)
            return null
        }

        if (!hasInternet()) {
            announce("No internet connection. Say retry or stop.", isUrgent = true)
            setRetry(RetryKind.NAVIGATION)
            return null
        }

        val bodyJson = buildRoutesRequestBody(origin, destination)
        val headers = mapOf(
            "X-Goog-Api-Key" to googleMapsApiKey,
            "X-Goog-FieldMask" to ROUTES_FIELD_MASK
        )

        var responseJson: String? = null
        for (attempt in 1..3) {
            val result = postJson(ROUTES_URL, bodyJson, headers)
            if (result.isSuccess) {
                responseJson = result.getOrNull()
                break
            }
            val errMsg = result.exceptionOrNull()?.message.orEmpty()
            Log.e(TAG, "Routes API attempt $attempt failed: $errMsg")

            if (isNonTransientHttpError(errMsg)) {
                break
            }
            if (attempt < 3) {
                announce("Route network error. Retrying, attempt ${attempt + 1} of 3.")
                delay(1_000L)
            }
        }

        if (responseJson == null) {
            announce("Unable to generate route. Say retry or stop.", isUrgent = true)
            setRetry(RetryKind.NAVIGATION)
            return null
        }

        return try {
            val root = JSONObject(responseJson)
            val routes = root.optJSONArray("routes")
            if (routes == null || routes.length() == 0) {
                announce("No walking route is available. Please specify another destination.")
                return null
            }

            val routeObj = routes.getJSONObject(0)
            val encodedPolyline = routeObj.optJSONObject("polyline")
                ?.optString("encodedPolyline", "")
                .orEmpty()
            val decodedPolyline = if (encodedPolyline.isNotEmpty()) {
                decodePolyline(encodedPolyline)
            } else {
                emptyList()
            }

            val legs = routeObj.optJSONArray("legs")
            if (legs == null || legs.length() == 0) {
                announce("No walking route is available. Please specify another destination.")
                return null
            }

            val rawSteps = legs.getJSONObject(0).optJSONArray("steps")
            if (rawSteps == null || rawSteps.length() == 0) {
                val fallbackPoly = if (decodedPolyline.size >= 2) {
                    decodedPolyline
                } else {
                    listOf(origin, destination)
                }
                return RouteResult(
                    steps = listOf(RouteStep("arrive at your destination", destination)),
                    polyline = fallbackPoly
                )
            }

            val parsedSteps = mutableListOf<RouteStep>()
            for (i in 0 until rawSteps.length()) {
                val stepObj = rawSteps.getJSONObject(i)
                val navObj = stepObj.optJSONObject("navigationInstruction")
                val maneuver = navObj?.optString("maneuver", "")
                    ?.let { if (it.equals("null", ignoreCase = true)) "" else it }
                    .orEmpty()
                val rawText = navObj?.optString("instructions", "")
                    ?.let { if (it.equals("null", ignoreCase = true)) "" else it }
                    .orEmpty()

                val point = stepObj.optJSONObject("startLocation").toLatLngOrNull()
                    ?: stepObj.optJSONObject("endLocation").toLatLngOrNull()
                    ?: continue

                if (i == 0 && (maneuver == "DEPART" || maneuver.isEmpty()) && rawSteps.length() > 1) {
                    continue
                }
                if (i == rawSteps.length() - 1 && maneuver == "ARRIVE") {
                    continue
                }

                parsedSteps.add(RouteStep(formatGoogleManeuverInstruction(maneuver, rawText), point))
            }

            val lastEndPoint = rawSteps.getJSONObject(rawSteps.length() - 1)
                .optJSONObject("endLocation").toLatLngOrNull() ?: destination
            parsedSteps.add(RouteStep("arrive at your destination", lastEndPoint))

            val finalPolyline = if (decodedPolyline.size >= 2) {
                decodedPolyline
            } else {
                listOf(origin) + parsedSteps.map { it.point }
            }

            RouteResult(steps = parsedSteps, polyline = finalPolyline)
        } catch (e: Exception) {
            Log.e(TAG, "Route parse error: ${e.message}")
            announce("Error reading route details. Please try again.")
            null
        }
    }

    private fun buildRoutesRequestBody(origin: LatLng, destination: LatLng): String {
        val originObj = JSONObject().put(
            "location",
            JSONObject().put(
                "latLng",
                JSONObject()
                    .put("latitude", origin.lat)
                    .put("longitude", origin.lng)
            )
        )
        val destinationObj = JSONObject().put(
            "location",
            JSONObject().put(
                "latLng",
                JSONObject()
                    .put("latitude", destination.lat)
                    .put("longitude", destination.lng)
            )
        )
        // Note: omit routingPreference when travelMode is WALK.
        return JSONObject()
            .put("origin", originObj)
            .put("destination", destinationObj)
            .put("travelMode", "WALK")
            .put("languageCode", "en-US")
            .put("units", "METRIC")
            .toString()
    }

    private fun JSONObject?.toLatLngOrNull(): LatLng? {
        val latLng = this?.optJSONObject("latLng") ?: return null
        val lat = latLng.optDouble("latitude", Double.NaN)
        val lng = latLng.optDouble("longitude", Double.NaN)
        return if (lat.isNaN() || lng.isNaN()) null else LatLng(lat, lng)
    }

    private fun decodePolyline(encoded: String): List<LatLng> {
        val poly = mutableListOf<LatLng>()
        var index = 0
        val len = encoded.length
        var lat = 0
        var lng = 0

        while (index < len) {
            var b: Int
            var shift = 0
            var result = 0
            do {
                if (index >= len) return poly
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20)
            val dlat = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
            lat += dlat

            shift = 0
            result = 0
            do {
                if (index >= len) return poly
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20)
            val dlng = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
            lng += dlng

            poly.add(LatLng(lat / 1E5, lng / 1E5))
        }
        return poly
    }

    private fun startGpsSignalWatchdog() {
        gpsWatchdogJob?.cancel()
        gpsWatchdogJob = scope.launch {
            var recoveryAttempts = 0
            while (isNavigating && activeEngine != null) {
                delay(5_000L)
                val elapsed = System.currentTimeMillis() - lastGpsFixTimeMs
                if (elapsed > 15_000L) {
                    Log.d(TAG, "Watchdog: no GPS update for ${elapsed}ms")
                    recoveryAttempts += 1
                    if (recoveryAttempts <= 3) {
                        announce(
                            "GPS signal lost. Attempting recovery, attempt $recoveryAttempts of 3.",
                            isUrgent = true
                        )
                        val recovered = withTimeoutOrNull(8_000L) { getLocationOnce() }
                        if (recovered != null) {
                            lastGpsFixTimeMs = System.currentTimeMillis()
                            recoveryAttempts = 0
                            val recoveredPoint = LatLng(recovered.latitude, recovered.longitude)
                            lastKnownPoint = recoveredPoint
                            onLocationUpdate?.invoke(recoveredPoint)
                            activeEngine?.let { engine ->
                                engine.onLocation(recoveredPoint)
                                if (engine.finished) {
                                    finishSession("Arrived at destination")
                                    return@launch
                                }
                            }
                        }
                    } else {
                        announce("GPS signal lost. Obstacle alerts remain active.", isUrgent = true)
                        recoveryAttempts = 0
                        delay(15_000L)
                    }
                } else {
                    recoveryAttempts = 0
                }
            }
        }
    }

    private fun finishSession(status: String) {
        gpsWatchdogJob?.cancel()
        gpsWatchdogJob = null
        client.removeLocationUpdates(locationCallback)
        activeEngine = null
        isNavigating = false
        lastDestination = null
        setRetry(null)
        onStateChanged?.invoke(false, status)
    }

    @SuppressLint("MissingPermission")
    private suspend fun getLastKnownLocationOrNull(): Location? {
        return suspendCancellableCoroutine { continuation ->
            client.lastLocation
                .addOnSuccessListener { if (continuation.isActive) continuation.resume(it) }
                .addOnFailureListener { if (continuation.isActive) continuation.resume(null) }
                .addOnCanceledListener { if (continuation.isActive) continuation.resume(null) }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun getLocationOnce(): Location? {
        return suspendCancellableCoroutine { continuation ->
            val cancelToken = CancellationTokenSource()
            continuation.invokeOnCancellation { cancelToken.cancel() }
            client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cancelToken.token)
                .addOnSuccessListener { if (continuation.isActive) continuation.resume(it) }
                .addOnFailureListener { if (continuation.isActive) continuation.resume(null) }
                .addOnCanceledListener { if (continuation.isActive) continuation.resume(null) }
        }
    }

    private suspend fun postJson(
        urlString: String,
        bodyJson: String,
        headers: Map<String, String>
    ): Result<String> = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            val url = URL(urlString)
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "application/json")
                headers.forEach { (key, value) -> setRequestProperty(key, value) }
                connectTimeout = 10_000
                readTimeout = 10_000
            }
            connection.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(bodyJson)
                writer.flush()
            }
            val code = connection.responseCode
            if (code in 200..299) {
                Result.success(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            } else {
                val err = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                Result.failure(Exception("HTTP $code: ${err.take(250)}"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            connection?.disconnect()
        }
    }

    private fun formatGoogleManeuverInstruction(
        maneuver: String,
        fallbackInstructions: String
    ): String {
        return when (maneuver.uppercase(Locale.US).trim()) {
            "TURN_SLIGHT_LEFT" -> "keep slight left"
            "TURN_SHARP_LEFT" -> "turn sharp left"
            "TURN_LEFT" -> "turn left"
            "TURN_SLIGHT_RIGHT" -> "keep slight right"
            "TURN_SHARP_RIGHT" -> "turn sharp right"
            "TURN_RIGHT" -> "turn right"
            "UTURN_LEFT", "UTURN_RIGHT" -> "make a U-turn"
            "STRAIGHT", "NAME_CHANGE" -> "continue straight"
            "RAMP_LEFT", "FORK_LEFT" -> "keep left"
            "RAMP_RIGHT", "FORK_RIGHT" -> "keep right"
            "MERGE" -> "merge ahead"
            "ROUNDABOUT_LEFT", "ROUNDABOUT_RIGHT" -> "enter the roundabout"
            "DEPART" -> "start walking straight"
            "FERRY", "FERRY_TRAIN" -> "take the ferry"
            else -> {
                val cleaned = fallbackInstructions
                    .replace(Regex("\\s+"), " ")
                    .substringBefore(".")
                    .substringBefore("\n")
                    .trim()
                if (cleaned.isNotEmpty()) {
                    cleaned.split(" ").take(3).joinToString(" ")
                        .replaceFirstChar { it.lowercase(Locale.US) }
                } else {
                    "continue straight"
                }
            }
        }
    }
}