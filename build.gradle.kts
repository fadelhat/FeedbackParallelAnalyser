plugins {
    application
}

group = "com.ulfg"
version = "1.0.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

// ZERO runtime dependencies: the whole service uses only the JDK
// (com.sun.net.httpserver, java.net.http, java.util.concurrent).
dependencies { }

application {
    mainClass = "com.ulfg.mlpipeline.App"
}

// Convenience launchers for the evidence tools:
//   gradle loadTest [-Pargs="500 100"]   gradle stressTest   gradle benchmarkCpu
fun toolTask(name: String, main: String, defaultArgs: List<String>) =
    tasks.register<JavaExec>(name) {
        group = "verification"
        classpath = sourceSets["main"].runtimeClasspath
        mainClass.set(main)
        args = (findProperty("args") as String?)?.split(" ") ?: defaultArgs
    }

toolTask("loadTest", "com.ulfg.mlpipeline.tools.LoadTest", listOf("300", "32"))
toolTask("stressTest", "com.ulfg.mlpipeline.tools.StressTest", listOf())
toolTask("benchmarkCpu", "com.ulfg.mlpipeline.tools.BenchmarkCpu", listOf("200000", "60"))
