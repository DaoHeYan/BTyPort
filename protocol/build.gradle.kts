plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

sourceSets {
    test {
        resources.srcDir(rootProject.file("protocol/fixtures"))
    }
}

dependencies {
    testImplementation(libs.junit)
}
