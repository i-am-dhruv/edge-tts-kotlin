plugins {
  alias(libs.plugins.android.library)
  id("maven-publish")
}

android {
  namespace = "com.edgetts"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    minSdk = 24
    consumerProguardFiles("consumer-rules.pro")
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }

  publishing {
    singleVariant("release") {
      withSourcesJar()
    }
  }
}

dependencies {
  api(libs.kotlinx.coroutines.core)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.okhttp)
  implementation(libs.moshi.kotlin)

  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
}

afterEvaluate {
  publishing {
    publications {
      register<MavenPublication>("release") {
        from(components["release"])

        groupId = (findProperty("group") as? String)?.takeIf { it.isNotBlank() }
          ?: System.getenv("GROUP")?.takeIf { it.isNotBlank() }
          ?: "com.github.edgetts"
        artifactId = (findProperty("artifact") as? String)?.takeIf { it.isNotBlank() }
          ?: System.getenv("ARTIFACT")?.takeIf { it.isNotBlank() }
          ?: "edgetts"
        version = (findProperty("version") as? String)?.takeIf { it.isNotBlank() && it != "unspecified" }
          ?: System.getenv("VERSION")?.takeIf { it.isNotBlank() }
          ?: "1.0.0"

        pom {
          name.set("EdgeTTS Kotlin")
          description.set("Standalone Kotlin Android library for Microsoft Edge neural text-to-speech with Coroutines/Flow streaming, word timings, subtitle generation, and Android playback.")
          licenses {
            license {
              name.set("MIT License")
              url.set("https://opensource.org/licenses/MIT")
            }
          }
        }
      }
    }
  }
}
