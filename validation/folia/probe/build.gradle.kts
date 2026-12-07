plugins {
    java
}

version = "1.0.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://jitpack.io")
    maven("https://repo.rosewooddev.io/repository/public/")
}

dependencies {
    compileOnly("dev.folia:folia-api:26.2.build.7-beta")
    compileOnly("com.github.YiC200333:XConomyAPI:2.25.1")
    compileOnly("org.black_ixx:playerpoints:3.3.3")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(25)
}
