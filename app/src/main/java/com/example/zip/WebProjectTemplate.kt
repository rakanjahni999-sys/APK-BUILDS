package com.example.zip

import com.example.model.ProjectFile
import java.nio.charset.StandardCharsets

object WebProjectTemplate {

    private val PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

    const val WORKFLOW_PATH = ".github/workflows/build.yml"

    val defaultWorkflowYaml: String = """
        name: Build Debug APK

        on:
          push:
            branches:
              - "**"
          workflow_dispatch:

        permissions:
          contents: read

        jobs:
          build:
            runs-on: ubuntu-latest

            steps:
              - name: Checkout repository
                uses: actions/checkout@v4

              - name: Set up JDK 17
                uses: actions/setup-java@v4
                with:
                  distribution: temurin
                  java-version: "17"

              - name: Setup Gradle
                uses: gradle/actions/setup-gradle@v4
                with:
                  gradle-version: "8.10.2"
                  cache-disabled: false

              - name: Ensure debug keystore
                run: |
                  mkdir -p "${'$'}HOME/.android"
                  if [ ! -f "${'$'}HOME/.android/debug.keystore" ]; then
                    keytool -genkeypair -v -keystore "${'$'}HOME/.android/debug.keystore" -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
                  fi

              - name: Build Debug APK
                run: |
                  if [ -f "./gradlew" ]; then
                    chmod +x ./gradlew
                    ./gradlew :app:assembleDebug --no-daemon --parallel --build-cache -x lint -x test
                  else
                    gradle :app:assembleDebug --no-daemon --parallel --build-cache -x lint -x test
                  fi

              - name: Upload Debug APK
                uses: actions/upload-artifact@v4
                with:
                  name: app-debug-apk
                  path: "**/build/outputs/apk/debug/*.apk"
                  compression-level: 0
                  if-no-files-found: error
    """.trimIndent() + "\n"

    fun isValidPackageName(packageName: String): Boolean {
        val trimmed = packageName.trim()
        if (trimmed.length > 150) return false
        return PACKAGE_REGEX.matches(trimmed)
    }

    fun sanitizePackageSegment(raw: String): String {
        val cleaned = raw.lowercase()
            .replace(Regex("[^a-z0-9]"), "")
            .trim()
        if (cleaned.isEmpty()) return "webapp"
        return if (cleaned.first().isDigit()) "app$cleaned" else cleaned
    }

    fun wrapWebFiles(
        webFiles: List<ProjectFile>,
        appName: String,
        packageName: String
    ): List<ProjectFile> {
        require(isValidPackageName(packageName)) { "Invalid package name: $packageName" }
        val safeAppName = escapeXml(appName.trim().ifEmpty { "WebApp" })
        val pkgPath = packageName.trim().replace('.', '/')

        val result = mutableListOf<ProjectFile>()

        // Copy web assets under app/src/main/assets/www/
        for (file in webFiles) {
            val normalized = file.relativePath.trimStart('/')
            if (normalized.isEmpty()) continue
            result.add(
                ProjectFile(
                    relativePath = "app/src/main/assets/www/$normalized",
                    bytes = file.bytes,
                    isExecutable = false
                )
            )
        }

        // Minimal, fast-building Android Gradle project (zero heavy dependencies)
        result.add(textFile("settings.gradle", settingsGradle(appName)))
        result.add(textFile("build.gradle", rootBuildGradle()))
        result.add(textFile("gradle.properties", gradleProperties()))
        result.add(textFile("app/build.gradle", appBuildGradle(packageName.trim())))
        result.add(textFile("app/src/main/AndroidManifest.xml", androidManifest()))
        result.add(
            textFile(
                "app/src/main/java/$pkgPath/MainActivity.kt",
                mainActivityKt(packageName.trim())
            )
        )
        result.add(textFile("app/src/main/res/values/strings.xml", stringsXml(safeAppName)))
        result.add(textFile("app/src/main/res/values/styles.xml", stylesXml()))
        result.add(textFile("app/src/main/res/drawable/ic_launcher_bg.xml", launcherBgXml()))
        result.add(textFile("app/src/main/res/drawable/ic_launcher_fg.xml", launcherFgXml()))
        result.add(textFile("app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml", adaptiveIconXml()))
        result.add(textFile(WORKFLOW_PATH, defaultWorkflowYaml))

        return result
    }

    private fun textFile(path: String, content: String): ProjectFile =
        ProjectFile(relativePath = path, bytes = content.toByteArray(StandardCharsets.UTF_8))

    private fun escapeXml(raw: String): String = raw
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "\\'")

    private fun escapeGradleString(raw: String): String = raw
        .replace("\\", "")
        .replace("\"", "")
        .replace("\n", " ")
        .trim()
        .ifEmpty { "WebApp" }

    private fun settingsGradle(appName: String): String = """
        pluginManagement {
            repositories {
                google()
                mavenCentral()
                gradlePluginPortal()
            }
        }
        dependencyResolutionManagement {
            repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
            repositories {
                google()
                mavenCentral()
            }
        }
        rootProject.name = "${escapeGradleString(appName)}"
        include ':app'
    """.trimIndent() + "\n"

    private fun rootBuildGradle(): String = """
        plugins {
            id 'com.android.application' version '8.7.3' apply false
            id 'org.jetbrains.kotlin.android' version '1.9.25' apply false
        }
    """.trimIndent() + "\n"

    private fun gradleProperties(): String = """
        org.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8
        android.useAndroidX=true
        android.nonTransitiveRClass=true
        kotlin.code.style=official
    """.trimIndent() + "\n"

    private fun appBuildGradle(packageName: String): String = """
        plugins {
            id 'com.android.application'
            id 'org.jetbrains.kotlin.android'
        }

        android {
            namespace '$packageName'
            compileSdk 34

            defaultConfig {
                applicationId '$packageName'
                minSdk 26
                targetSdk 34
                versionCode 1
                versionName '1.0'
            }

            buildTypes {
                debug {
                    minifyEnabled false
                }
                release {
                    minifyEnabled false
                }
            }

            compileOptions {
                sourceCompatibility JavaVersion.VERSION_17
                targetCompatibility JavaVersion.VERSION_17
            }

            kotlinOptions {
                jvmTarget = '17'
            }
        }

        dependencies {
        }
    """.trimIndent() + "\n"

    private fun androidManifest(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <manifest xmlns:android="http://schemas.android.com/apk/res/android">

            <uses-permission android:name="android.permission.INTERNET" />

            <application
                android:allowBackup="true"
                android:hardwareAccelerated="true"
                android:icon="@mipmap/ic_launcher"
                android:label="@string/app_name"
                android:roundIcon="@mipmap/ic_launcher"
                android:supportsRtl="true"
                android:theme="@style/AppTheme"
                android:usesCleartextTraffic="true">
                <activity
                    android:name=".MainActivity"
                    android:configChanges="orientation|screenSize|keyboardHidden"
                    android:exported="true">
                    <intent-filter>
                        <action android:name="android.intent.action.MAIN" />
                        <category android:name="android.intent.category.LAUNCHER" />
                    </intent-filter>
                </activity>
            </application>
        </manifest>
    """.trimIndent() + "\n"

    private fun mainActivityKt(packageName: String): String = """
        package $packageName

        import android.annotation.SuppressLint
        import android.app.Activity
        import android.content.Intent
        import android.graphics.Color
        import android.net.Uri
        import android.os.Bundle
        import android.view.ViewGroup
        import android.webkit.WebChromeClient
        import android.webkit.WebResourceRequest
        import android.webkit.WebSettings
        import android.webkit.WebView
        import android.webkit.WebViewClient
        import android.widget.FrameLayout

        class MainActivity : Activity() {

            private lateinit var webView: WebView

            @SuppressLint("SetJavaScriptEnabled")
            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)

                val container = FrameLayout(this).apply {
                    setBackgroundColor(Color.BLACK)
                }

                webView = WebView(this).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        allowFileAccess = true
                        allowContentAccess = true
                        loadWithOverviewMode = true
                        useWideViewPort = true
                        builtInZoomControls = false
                        displayZoomControls = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    }
                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val url = request?.url ?: return false
                            val scheme = url.scheme?.lowercase()
                            if (scheme == "file" || scheme == "data" || scheme == "about") {
                                return false
                            }
                            if (scheme == "http" || scheme == "https") {
                                return false
                            }
                            return try {
                                startActivity(Intent(Intent.ACTION_VIEW, url))
                                true
                            } catch (_: Exception) {
                                true
                            }
                        }
                    }
                }

                container.addView(webView)
                setContentView(container)

                if (savedInstanceState != null) {
                    webView.restoreState(savedInstanceState)
                } else {
                    webView.loadUrl("file:///android_asset/www/index.html")
                }
            }

            override fun onSaveInstanceState(outState: Bundle) {
                super.onSaveInstanceState(outState)
                webView.saveState(outState)
            }

            @Deprecated("Deprecated in Java")
            override fun onBackPressed() {
                if (this::webView.isInitialized && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    super.onBackPressed()
                }
            }

            override fun onDestroy() {
                if (this::webView.isInitialized) {
                    webView.destroy()
                }
                super.onDestroy()
            }
        }
    """.trimIndent() + "\n"

    private fun stringsXml(safeAppName: String): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <resources>
            <string name="app_name">$safeAppName</string>
        </resources>
    """.trimIndent() + "\n"

    private fun stylesXml(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <resources>
            <style name="AppTheme" parent="android:Theme.DeviceDefault.NoActionBar">
                <item name="android:windowBackground">@android:color/black</item>
                <item name="android:statusBarColor">@android:color/black</item>
            </style>
        </resources>
    """.trimIndent() + "\n"

    private fun launcherBgXml(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <shape xmlns:android="http://schemas.android.com/apk/res/android"
            android:shape="rectangle">
            <solid android:color="#0F172A" />
        </shape>
    """.trimIndent() + "\n"

    private fun launcherFgXml(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <vector xmlns:android="http://schemas.android.com/apk/res/android"
            android:width="108dp"
            android:height="108dp"
            android:viewportWidth="108"
            android:viewportHeight="108">
            <path
                android:fillColor="#10B981"
                android:pathData="M54,28L76,41v26L54,80L32,67V41L54,28z" />
            <path
                android:fillColor="#38BDF8"
                android:pathData="M54,38l12,7v14l-12,7l-12,-7V45L54,38z" />
        </vector>
    """.trimIndent() + "\n"

    private fun adaptiveIconXml(): String = """
        <?xml version="1.0" encoding="utf-8"?>
        <adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
            <background android:drawable="@drawable/ic_launcher_bg" />
            <foreground android:drawable="@drawable/ic_launcher_fg" />
        </adaptive-icon>
    """.trimIndent() + "\n"
}
