version = 3

cloudstream {
    description = "SweetFox - TMDB + vidqueen provider v3"
    authors = listOf("Yato0226")
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
    language = "en"
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.fragment:fragment-ktx:1.6.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.1")
}

android {
    namespace = "com.sweetfox"
}