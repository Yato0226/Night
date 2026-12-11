version = 7

cloudstream {
    description = "ReAnime - flixcloud stream provider v7"
    authors = listOf("Yato0226")
    status = 1
    tvTypes = listOf("Anime")
    language = "en"
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.1")
}

android {
    namespace = "com.reanime"
}