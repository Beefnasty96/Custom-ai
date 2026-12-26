plugins { kotlin("jvm") }

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }

dependencies {
    implementation("org.jsoup:jsoup:1.21.2")
    compileOnly("org.jspecify:jspecify:1.0.0")
    testImplementation(kotlin("test"))
}
tasks.test { useJUnitPlatform() }
