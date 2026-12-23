buildscript {
	dependencies {
		constraints {
			// GHSA-j288-q9x7-2f5v: commons-compress 1.27.1 (Spring Boot Gradle plugin) brings 3.16.0;
			// drop once the plugin's own classpath resolves >= 3.22.0.
			classpath("org.apache.commons:commons-lang3:3.22.0") { because("GHSA-j288-q9x7-2f5v") }
		}
	}
}

plugins {
	java
	`java-test-fixtures`
	`jvm-test-suite`
	id("org.springframework.boot") version "4.2.0"
	id("io.spring.dependency-management") version "1.1.7"
}

group = "dev.agentrunner"
version = "0.0.1-SNAPSHOT"

// CVE-2026-118028 (tomcat-embed-core 11.0.27, from the Boot 4.2.0 BOM); drop once the Boot version
// above manages >= 11.0.29.
extra["tomcat.version"] = "11.0.30"

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(21)
	}
}

repositories {
	mavenCentral()
}

// Shared between the "test" suite (mocked, no Docker) and "integrationTest" (real Postgres),
// so the two never drift apart on which Boot test starter versions they exercise.
val sharedTestDependencies = listOf(
	"org.springframework.boot:spring-boot-starter-flyway-test",
	"org.springframework.boot:spring-boot-starter-jdbc-test",
	"org.springframework.boot:spring-boot-starter-webmvc-test")

dependencies {
	implementation("org.springframework.boot:spring-boot-starter-actuator")
	implementation("org.springframework.boot:spring-boot-starter-flyway")
	implementation("org.springframework.boot:spring-boot-starter-jdbc")
	implementation("org.springframework.boot:spring-boot-starter-webmvc")
	implementation("org.springframework.boot:spring-boot-starter-security")
	implementation("org.springframework.boot:spring-boot-starter-validation")
	implementation("org.flywaydb:flyway-database-postgresql")
	// implementation, not runtimeOnly: RunNotificationListener uses PGConnection.getNotifications.
	implementation("org.postgresql:postgresql")
	// Not in the Boot BOM. 3.3.x is the release line built against Spring Boot 4.2.
	implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.3.0")
	runtimeOnly("io.micrometer:micrometer-registry-prometheus")
	// Tracing bridge, W3C propagation and OTLP export. The starter's OkHttp sender would bring
	// okhttp, okio and the Kotlin stdlib, so the JDK sender (java.net.http) replaces it.
	runtimeOnly("org.springframework.boot:spring-boot-starter-opentelemetry") {
		exclude(group = "io.opentelemetry", module = "opentelemetry-exporter-sender-okhttp")
	}
	runtimeOnly("io.opentelemetry:opentelemetry-exporter-sender-jdk")
	developmentOnly("org.springframework.boot:spring-boot-devtools")
	sharedTestDependencies.forEach { testImplementation(it) }
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")

	// The shared Testcontainers Postgres config (src/testFixtures) is also the throwaway
	// database for bootTestRun, so its dependencies are api, not implementation: consumers
	// need PostgreSQLContainer on their own compile classpath to reference the bean's type.
	testFixturesApi("org.springframework.boot:spring-boot-testcontainers")
	testFixturesApi("org.testcontainers:testcontainers-postgresql")
}

testing {
	suites {
		named<JvmTestSuite>("test") {
			useJUnitJupiter()
		}

		// src/integrationTest/java: real Postgres via Testcontainers, no mocks. "test" still
		// runs without Docker; "check" runs both (see tasks.check below).
		register<JvmTestSuite>("integrationTest") {
			useJUnitJupiter()

			dependencies {
				// Suites other than "test" don't see the project's own classes by default.
				implementation(project())
				// "test" gets src/testFixtures automatically; this custom suite does not.
				implementation(testFixtures(project()))
				sharedTestDependencies.forEach { implementation(it) }
				// InMemorySpanExporter for TracingIT; versions come from the Boot BOM.
				implementation("io.opentelemetry:opentelemetry-sdk-testing")
				// Tracer for the ECS log test; the runtime classpath already carries it.
				implementation("io.micrometer:micrometer-tracing")
			}

			targets {
				all {
					testTask.configure {
						shouldRunAfter("test")

						// ./gradlew integrationTest -PupdateOpenApi rewrites openapi.json instead
						// of failing OpenApiDriftIT; the flag is an input so the task still runs
						// when only the flag changed.
						val updateOpenApi = project.hasProperty("updateOpenApi")
						systemProperty("updateOpenApi", updateOpenApi.toString())
						systemProperty("openApiFile", file("openapi.json").absolutePath)
						inputs.property("updateOpenApi", updateOpenApi)
						if (updateOpenApi) {
							outputs.upToDateWhen { false }
						}
					}
				}
			}
		}
	}
}

tasks.named("check") {
	dependsOn(testing.suites.named("integrationTest"))
}
