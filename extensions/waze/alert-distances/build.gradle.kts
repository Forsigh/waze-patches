extension {
    name = "extensions/waze/alert-distances.mpe"
}

android {
    namespace = "io.github.forsigh.waze.extension.alertdistances"

    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Android Auto: Waze ships these libraries unobfuscated; the extension only links against them.
    compileOnly("androidx.car.app:app:1.7.0")
}
