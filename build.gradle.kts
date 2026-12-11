import com.google.cloud.tools.jib.gradle.extension.layerfilter.Configuration

buildscript {
	repositories {
		mavenCentral()
	}
	dependencies {
		classpath("com.google.cloud.tools:jib-layer-filter-extension-gradle:0.3.0")
	}
}

plugins {
	kotlin("jvm") version "2.3.21"
	kotlin("kapt") version "2.3.21"
	kotlin("plugin.spring") version "2.3.21"
	id("org.springframework.boot") version "4.1.0"
	id("io.spring.dependency-management") version "1.1.7"
	kotlin("plugin.jpa") version "2.3.21"
	id("com.google.cloud.tools.jib") version "3.5.5"
}

group = "app.spammy"
version = "0.0.1-SNAPSHOT"

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(21)
	}
}

repositories {
	mavenCentral()
}

dependencies {
	implementation("org.springframework.boot:spring-boot-starter-actuator")
	implementation("org.springframework.boot:spring-boot-starter-data-jpa")
	implementation("org.springframework.boot:spring-boot-starter-data-redis")
	implementation("com.querydsl:querydsl-jpa:5.1.0:jakarta")
	implementation("com.google.firebase:firebase-admin:9.10.0")
	implementation("org.springframework.boot:spring-boot-starter-flyway")
	implementation("org.springframework.boot:spring-boot-starter-security")
	implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
	implementation("org.springframework.boot:spring-boot-starter-validation")
	implementation("org.springframework.boot:spring-boot-starter-webmvc")
	implementation("org.springframework.boot:spring-boot-starter-kafka")
	implementation("org.flywaydb:flyway-database-postgresql")
	implementation("org.jsoup:jsoup:1.22.2")
	implementation("org.jetbrains.kotlin:kotlin-reflect")
	implementation("tools.jackson.module:jackson-module-kotlin")
	developmentOnly("org.springframework.boot:spring-boot-devtools")
	// H2 #4302: DDL 연결 종료 후 다른 연결에서 CHECK 제약 검증이 실패하는 오류 수정.
	runtimeOnly("com.h2database:h2:2.5.250")
	runtimeOnly("org.postgresql:postgresql")
	annotationProcessor("org.springframework.boot:spring-boot-configuration-processor")
	kapt("com.querydsl:querydsl-apt:5.1.0:jakarta")
	testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
	testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
	compilerOptions {
		freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
	}
}

kapt {
	correctErrorTypes = true
}

allOpen {
	annotation("jakarta.persistence.Entity")
	annotation("jakarta.persistence.MappedSuperclass")
	annotation("jakarta.persistence.Embeddable")
}

tasks.test {
	useJUnitPlatform()
	testLogging.events("passed", "failed")
	maxHeapSize = "1g"
}

tasks.named<org.springframework.boot.gradle.tasks.run.BootRun>("bootRun") {
	// 환경변수로 지정한 JVM 옵션을 우선하고, 없으면 배포 이미지와 같은 기본값을 사용한다.
	environment("JAVA_TOOL_OPTIONS", providers.environmentVariable("JAVA_TOOL_OPTIONS")
		.orElse("-Djdk.httpclient.keepalive.timeout=4").get())
}

val seedTools = sourceSets.create("seed") {
	compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
	runtimeClasspath += sourceSets.main.get().runtimeClasspath
}

tasks.register<JavaExec>("generateBattleMapSeed") {
	classpath = seedTools.runtimeClasspath
	mainClass.set("app.spammy.hof.battle.seed.BattleMapSeedGenerator")
}

jib {
	configurationName = "productionRuntimeClasspath"
	pluginExtensions {
		pluginExtension {
			implementation = "com.google.cloud.tools.jib.gradle.extension.layerfilter.JibLayerFilterExtension"
			configuration(Action<Configuration> {
				// Jib은 레이어 하나를 PATCH 한 번에 올린다. Cloudflare 업로드 한도에 맞춰 의존성을 나눈다.
				filters {
					filter {
						glob = "/app/libs/{firebase-admin,gax,google,grpc,proto-google}-*.jar"
						toLayer = "Google Cloud dependencies"
					}
					filter {
						glob = "/app/libs/{hibernate,spring,tomcat}-*.jar"
						toLayer = "Spring runtime dependencies"
					}
				}
			})
		}
	}
	from {
		image = providers.gradleProperty("jibBaseImage").orElse("eclipse-temurin:21-jre-alpine").get()
		platforms {
			platform {
				architecture = "amd64"
				os = "linux"
			}
		}
	}
	to {
		image = providers.gradleProperty("jibImage").orElse("registry.spammy.app/hof-backend").get()
	}
	container {
		format = com.google.cloud.tools.jib.api.buildplan.ImageFormat.OCI
		mainClass = "app.spammy.hof.HofApplicationKt"
		workingDirectory = "/app"
		ports = listOf("8080")
		jvmFlags = listOf(
			"-XX:+UseContainerSupport",
			"-XX:MaxRAMPercentage=75.0",
			"-Duser.timezone=Asia/Seoul",
		)
		// .env의 JAVA_TOOL_OPTIONS로 유휴 연결 만료 시간(초)을 재정의할 수 있게 유지한다.
		environment = mapOf("JAVA_TOOL_OPTIONS" to "-Djdk.httpclient.keepalive.timeout=4")
		creationTime.set("USE_CURRENT_TIMESTAMP")
	}
}
