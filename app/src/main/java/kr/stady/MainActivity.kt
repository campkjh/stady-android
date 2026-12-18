package kr.stady

import android.app.Activity
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.util.Log
import java.security.MessageDigest
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.play.core.review.ReviewManagerFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import com.airbnb.lottie.compose.*
import com.kakao.sdk.auth.model.OAuthToken
import com.kakao.sdk.common.model.ApiError
import com.kakao.sdk.common.model.AuthError
import com.kakao.sdk.common.model.ClientError
import com.kakao.sdk.common.model.ClientErrorCause
import com.kakao.sdk.user.UserApiClient

class MainActivity : ComponentActivity() {

    // JavaScript Interface 클래스
    inner class WebAppInterface {

        @JavascriptInterface
        fun loginWithKakao() {
            runOnUiThread {
                this@MainActivity.loginWithKakao()
            }
        }

        @JavascriptInterface
        fun showNativeLogin() {
            runOnUiThread {
                showLoginDialog = true
            }
        }

        @JavascriptInterface
        fun showToast(message: String) {
            runOnUiThread {
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
            }
        }

        // 웹(appReview.ts)에서 window.Android.requestReview() 호출 시
        // Play 인앱 리뷰(별점) 프롬프트를 띄운다.
        @JavascriptInterface
        fun requestReview() {
            runOnUiThread {
                this@MainActivity.requestInAppReview()
            }
        }

        // 웹(useIap)에서 window.Android.iapPurchase(JSON) 호출 → Play Billing 구독 결제.
        @JavascriptInterface
        fun iapPurchase(json: String) {
            runOnUiThread { this@MainActivity.startIapPurchase(json) }
        }

        // 웹(useIap)에서 window.Android.iapRestore() 호출 → 기존 구독 복원.
        @JavascriptInterface
        fun iapRestore() {
            runOnUiThread { this@MainActivity.billingManager.restore() }
        }
    }

    private var webViewInstance: WebView? = null
    private lateinit var billingManager: BillingManager
    private var showLoginDialog by mutableStateOf(false)

    // WebView <input type="file"> 처리용 콜백 + 파일 선택 런처.
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = filePathCallback
            filePathCallback = null
            // WebChromeClient.FileChooserParams.parseResult() returns null for the
            // Android photo picker's ClipData result on some devices (e.g. Galaxy),
            // so the picked image never reached the WebView's <input type=file> and
            // upload silently did nothing. Extract the URIs manually — ClipData for
            // multi-select, getData() for single — and only fall back to parseResult.
            val data = result.data
            val uris: Array<Uri>? = if (result.resultCode == Activity.RESULT_OK && data != null) {
                val clip = data.clipData
                when {
                    clip != null && clip.itemCount > 0 ->
                        Array(clip.itemCount) { clip.getItemAt(it).uri }
                    data.data != null -> arrayOf(data.data!!)
                    else -> WebChromeClient.FileChooserParams.parseResult(result.resultCode, data)
                }
            } else {
                null
            }
            callback?.onReceiveValue(uris)
        }

    // WebChromeClient.onShowFileChooser 에서 호출. 시스템 파일/사진 선택창을 띄운다.
    fun openFileChooser(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams) {
        // 이전 콜백이 남아있으면 취소 처리.
        filePathCallback?.onReceiveValue(null)
        filePathCallback = callback
        try {
            fileChooserLauncher.launch(params.createIntent())
        } catch (e: Exception) {
            Log.e("StadyFileChooser", "파일 선택창 열기 실패", e)
            filePathCallback = null
            callback.onReceiveValue(null)
            Toast.makeText(this, "파일을 열 수 없습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    // Play 인앱 리뷰 플로우 실행.
    private fun requestInAppReview() {
        try {
            val manager = ReviewManagerFactory.create(this)
            manager.requestReviewFlow().addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    manager.launchReviewFlow(this, task.result)
                } else {
                    Log.w("StadyReview", "리뷰 플로우 요청 실패", task.exception)
                }
            }
        } catch (e: Exception) {
            Log.e("StadyReview", "인앱 리뷰 실행 실패", e)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 라이트 모드 강제 설정
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)

        installSplashScreen()
        super.onCreate(savedInstanceState)

        // 런타임 진단 로그 (서명/버전/Kakao 앱키)
        printDiagnostics()

        // 인앱결제(Play Billing) 매니저 — 결과 JSON 을 웹의 __STADY_IAP__.onResult 로 전달.
        billingManager = BillingManager(this) { resultJson ->
            runOnUiThread {
                webViewInstance?.evaluateJavascript(
                    "window.__STADY_IAP__ && window.__STADY_IAP__.onResult($resultJson);",
                    null
                )
            }
        }

        // 시스템 바 흰색 설정
        window.statusBarColor = android.graphics.Color.WHITE
        window.navigationBarColor = android.graphics.Color.WHITE

        // 시스템 바 아이콘 어둡게 설정 (라이트 모드)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = true
        insetsController.isAppearanceLightNavigationBars = true

        setContent {
            WebViewWithLoading(
                activity = this,
                showLoginDialog = showLoginDialog,
                onDismissLogin = { showLoginDialog = false },
                onLoginSuccess = { email, kakaoId, nickname ->
                    handleKakaoLoginSuccess(email, kakaoId, nickname)
                }
            )
        }
    }

    fun loginWithKakao() {
        val context = this

        Log.d("KakaoLogin", "===== 카카오 로그인 시작 =====")
        Log.d("KakaoLogin", "카카오톡 설치 여부: ${UserApiClient.instance.isKakaoTalkLoginAvailable(context)}")

        // 카카오 로그인 콜백
        val callback: (OAuthToken?, Throwable?) -> Unit = { token, error ->
            if (error != null) {
                logKakaoError("account callback", error)
                Toast.makeText(context, "로그인 실패: ${error.message}", Toast.LENGTH_SHORT).show()
            } else if (token != null) {
                Log.i("KakaoLogin", "카카오 로그인 성공 ${token.accessToken}")

                // 사용자 정보 요청
                UserApiClient.instance.me { user, userError ->
                    if (userError != null) {
                        logKakaoError("UserApiClient.me", userError)
                        Toast.makeText(context, "사용자 정보 요청 실패", Toast.LENGTH_SHORT).show()
                    } else if (user != null) {
                        val kakaoId = user.id.toString()
                        val email = user.kakaoAccount?.email ?: "kakao_${kakaoId}@stady.app"
                        val nickname = user.kakaoAccount?.profile?.nickname ?: "사용자"

                        Log.i("KakaoLogin", "사용자 정보: email=$email, kakaoId=$kakaoId, nickname=$nickname")

                        // 웹뷰로 데이터 전달
                        handleKakaoLoginSuccess(email, kakaoId, nickname)

                        // 다이얼로그 닫기
                        showLoginDialog = false
                    }
                }
            }
        }

        // 카카오톡으로 로그인 시도
        if (UserApiClient.instance.isKakaoTalkLoginAvailable(context)) {
            Log.d("KakaoLogin", "카카오톡 앱으로 로그인 시도")
            UserApiClient.instance.loginWithKakaoTalk(context) { token, error ->
                if (error != null) {
                    logKakaoError("kakaotalk login", error)

                    // 사용자가 카카오톡 설치 후 디바이스 권한 요청 화면에서 로그인을 취소한 경우
                    if (error is ClientError && error.reason == ClientErrorCause.Cancelled) {
                        Log.d("KakaoLogin", "사용자가 로그인을 취소함")
                        return@loginWithKakaoTalk
                    }

                    // 카카오톡에 연결된 카카오계정이 없는 경우, 카카오계정으로 로그인 시도
                    Log.d("KakaoLogin", "카카오계정으로 전환")
                    UserApiClient.instance.loginWithKakaoAccount(context, callback = callback)
                } else if (token != null) {
                    Log.i("KakaoLogin", "카카오톡 로그인 성공 ${token.accessToken}")
                    callback(token, null)
                }
            }
        } else {
            // 카카오톡이 설치되어 있지 않은 경우, 카카오계정으로 로그인
            Log.d("KakaoLogin", "카카오톡이 없어서 카카오계정으로 로그인")
            UserApiClient.instance.loginWithKakaoAccount(context, callback = callback)
        }
    }

    private fun handleKakaoLoginSuccess(email: String, kakaoId: String, nickname: String) {
        val encodedEmail = Uri.encode(email)
        val encodedNickname = Uri.encode(nickname)
        val url = "https://stady.kr/api/auth/kakao/app?email=$encodedEmail&kakao_id=$kakaoId&nickname=$encodedNickname"

        Log.i("KakaoLogin", "이동할 URL: $url")

        runOnUiThread {
            webViewInstance?.loadUrl(url)
        }
    }

    fun setWebView(webView: WebView) {
        this.webViewInstance = webView
    }

    // 웹에서 넘어온 {planId, productId} 로 구독 결제를 시작한다.
    private fun startIapPurchase(json: String) {
        try {
            val obj = org.json.JSONObject(json)
            val planId = obj.optString("planId")
            val productId = obj.optString("productId")
            if (productId.isBlank()) {
                Toast.makeText(this, "상품 정보가 없어요.", Toast.LENGTH_SHORT).show()
                return
            }
            billingManager.purchase(this, planId, productId)
        } catch (e: Exception) {
            Log.e("StadyIAP", "iapPurchase 파싱 실패: $json", e)
        }
    }

    override fun onDestroy() {
        if (::billingManager.isInitialized) billingManager.endConnection()
        super.onDestroy()
    }

    private fun printDiagnostics() {
        Log.e("StadyDiag", "================ STADY DIAGNOSTICS ================")
        try {
            val pkgInfo = packageManager.getPackageInfo(packageName, 0)
            Log.e("StadyDiag", "packageName    = $packageName")
            Log.e("StadyDiag", "versionName    = ${pkgInfo.versionName}")
            @Suppress("DEPRECATION")
            val versionCode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                pkgInfo.versionCode.toLong()
            }
            Log.e("StadyDiag", "versionCode    = $versionCode")
            Log.e("StadyDiag", "installerPkg   = ${packageManager.getInstallerPackageName(packageName)}")
        } catch (e: Exception) {
            Log.e("StadyDiag", "package info failed", e)
        }

        // Kakao App Key (하드코딩/Manifest 값 확인용)
        try {
            val ai = packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
            val kakaoKey = ai.metaData?.getString("com.kakao.sdk.AppKey")
            Log.e("StadyDiag", "kakao AppKey   = $kakaoKey (manifest)")
        } catch (e: Exception) {
            Log.e("StadyDiag", "kakao AppKey lookup failed", e)
        }

        // 서명 인증서 (실행 중인 APK가 실제로 서명된 키)
        try {
            val info = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            }
            val signatures = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners ?: arrayOf()
            } else {
                @Suppress("DEPRECATION")
                info.signatures ?: arrayOf()
            }
            Log.e("StadyDiag", "signer count   = ${signatures.size}")
            for ((idx, signature) in signatures.withIndex()) {
                val sha1 = MessageDigest.getInstance("SHA-1").digest(signature.toByteArray())
                val sha256 = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                val keyHashBase64 = Base64.encodeToString(sha1, Base64.NO_WRAP)
                Log.e("StadyDiag", "signer[$idx] SHA-1   (hex)    = ${sha1.toHexColon()}")
                Log.e("StadyDiag", "signer[$idx] SHA-256 (hex)    = ${sha256.toHexColon()}")
                Log.e("StadyDiag", "signer[$idx] Kakao keyHash(B64) = $keyHashBase64")
            }
        } catch (e: Exception) {
            Log.e("StadyDiag", "signature lookup failed", e)
        }
        Log.e("StadyDiag", "===================================================")
    }

    private fun ByteArray.toHexColon(): String =
        joinToString(":") { String.format("%02X", it) }

    private fun logKakaoError(where: String, error: Throwable) {
        Log.e("KakaoLogin", "────── KAKAO ERROR @ $where ──────")
        Log.e("KakaoLogin", "class   = ${error.javaClass.name}")
        Log.e("KakaoLogin", "message = ${error.message}")
        when (error) {
            is AuthError -> {
                Log.e("KakaoLogin", "AuthError.statusCode = ${error.statusCode}")
                Log.e("KakaoLogin", "AuthError.response   = ${error.response}")
                val desc = error.response.errorDescription ?: ""
                if (desc.contains("hash", ignoreCase = true) ||
                    desc.contains("KOE101", ignoreCase = true) ||
                    desc.contains("KOE006", ignoreCase = true)) {
                    Log.e("KakaoLogin", "⚠️ KEY HASH / APP 설정 문제 의심. errorDescription=\"$desc\"")
                }
            }
            is ApiError -> {
                Log.e("KakaoLogin", "ApiError.statusCode = ${error.statusCode}")
                Log.e("KakaoLogin", "ApiError.response   = ${error.response}")
            }
            is ClientError -> {
                Log.e("KakaoLogin", "ClientError.reason = ${error.reason}")
            }
            else -> {
                Log.e("KakaoLogin", "unknown error type", error)
            }
        }
        Log.e("KakaoLogin", "──────────────────────────────────")
    }
}

@Composable
fun WebViewWithLoading(
    activity: MainActivity,
    showLoginDialog: Boolean,
    onDismissLogin: () -> Unit,
    onLoginSuccess: (String, String, String) -> Unit
) {
    var isLoading by remember { mutableStateOf(true) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    val context = LocalContext.current

    // WebView 인스턴스를 Activity에 전달
    LaunchedEffect(webView) {
        webView?.let { activity.setWebView(it) }
    }

    // 상태바 색상을 흰색으로 강제 설정
    val view = androidx.compose.ui.platform.LocalView.current
    SideEffect {
        val window = (view.context as? ComponentActivity)?.window
        window?.let {
            it.statusBarColor = android.graphics.Color.WHITE
            it.navigationBarColor = android.graphics.Color.WHITE

            val insetsController = WindowCompat.getInsetsController(it, view)
            insetsController.isAppearanceLightStatusBars = true
            insetsController.isAppearanceLightNavigationBars = true
        }
    }

    BackHandler {
        if (webView?.canGoBack() == true) {
            webView?.goBack()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        AndroidView(
            factory = { context ->
                // 쿠키 설정 (WebView 생성 전에 설정)
                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                cookieManager.setAcceptThirdPartyCookies(WebView(context), true)

                WebView(context).apply {
                    // 크기를 '부모를 꽉 채움'으로 명시한다. Compose AndroidView 는 기본이 WRAP_CONTENT 라
                    // WebView 가 CSS 100vh/100dvh 를 0px 로 계산했다 → vh 로 높이를 잡는 화면
                    // (모의고사 시험지 뷰어 등)이 높이 0 으로 접혀 흰 화면이 됐다.
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            isLoading = true
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            isLoading = false
                            // 쿠키 즉시 저장
                            CookieManager.getInstance().flush()
                        }
                    }
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true

                    // 갤럭시탭 등 태블릿에서 반응형(50/50 분할) 레이아웃이 device-width
                    // 기준으로 렌더되도록 뷰포트 설정.
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = true
                    settings.allowFileAccess = true
                    settings.allowContentAccess = true

                    // <input type="file"> 지원: 시스템 파일/사진 선택창을 연다.
                    // (이게 없으면 커뮤니티 사진 첨부 시 선택창이 아예 안 열린다.)
                    webChromeClient = object : WebChromeClient() {
                        override fun onShowFileChooser(
                            webView: WebView?,
                            filePathCallback: ValueCallback<Array<Uri>>,
                            fileChooserParams: FileChooserParams
                        ): Boolean {
                            activity.openFileChooser(filePathCallback, fileChooserParams)
                            return true
                        }
                    }

                    // 써드파티 쿠키 허용 (이 WebView에 대해)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                    // JavaScript Interface 등록
                    addJavascriptInterface(activity.WebAppInterface(), "Android")

                    // 앱 실행 시 WebView 캐시를 비운다. (iOS WebView와 동일)
                    // 안 그러면 안드로이드 WebView가 앱을 처음 켰던 시점의 옛 번들을
                    // 계속 써서, 웹(Vercel) 배포가 앱에 바로 반영되지 않는다(반응형/기능
                    // 변경이 안 보이는 원인). 매 실행마다 비워 최신 배포를 받게 한다.
                    clearCache(true)

                    // 디버그 빌드는 로컬 개발서버(adb reverse tcp:3200)를 로드해 아직
                    // 배포 전인 웹 변경(인앱결제 등)을 실기기에서 확인한다. 릴리즈는 stady.kr.
                    loadUrl(if (BuildConfig.DEBUG) "http://localhost:3200/mypage" else "https://stady.kr")
                }.also { webView = it }
            },
            update = { view ->
                // WebView가 이미 생성되어 있으면 재사용
                if (webView == null) {
                    webView = view
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        if (isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.White)
            ) {
                val composition by rememberLottieComposition(
                    LottieCompositionSpec.RawRes(R.raw.loading)
                )
                LottieAnimation(
                    composition = composition,
                    iterations = LottieConstants.IterateForever,
                    modifier = Modifier
                        .size(120.dp)
                        .align(Alignment.Center)
                )
            }
        }

        // 네이티브 로그인 다이얼로그
        if (showLoginDialog) {
            NativeLoginDialog(
                onDismiss = onDismissLogin,
                onKakaoLogin = { activity.loginWithKakao() }
            )
        }
    }
}

@Composable
fun NativeLoginDialog(
    onDismiss: () -> Unit,
    onKakaoLogin: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // 로고
                Text(
                    text = "🎓",
                    fontSize = 64.sp
                )

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = "스타디",
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.Black
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = "학습의 시작, 스타디와 함께!",
                    fontSize = 14.sp,
                    color = Color.Gray
                )

                Spacer(modifier = Modifier.height(32.dp))

                // 카카오 로그인 버튼
                Button(
                    onClick = onKakaoLogin,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFFFC84D)
                    )
                ) {
                    Text(
                        text = "카카오로 시작하기",
                        color = Color(0xFF3E1918),
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp
                    )
                }
            }
        }
    }
}
