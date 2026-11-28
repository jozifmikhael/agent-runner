plugins {
	java
	`jvm-test-suite`
	id("org.springframework.boot") version "4.1.1"
	id("io.spring.dependency-management") version "1.1.7"
}

group = "dev.agentrunner"
version = "0.0.1-SNAPSHOT"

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
	implementation("org.springframework.boot:spring-boot-starter-flyway")
	implementation("org.springframework.boot:spring-boot-starter-jdbc")
	implementation("org.springframework.boot:spring-boot-starter-webmvc")
	implementation("org.springframework.boot:spring-boot-starter-validation")
	implementation("org.flywaydb:flyway-database-postgresql")
	runtimeOnly("org.postgresql:postgresql")
	developmentOnly("org.springframework.boot:spring-boot-devtools")
	sharedTestDependencies.forEach { testImplementation(it) }
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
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
				sharedTestDependencies.forEach { implementation(it) }
				implementation("org.springframework.boot:spring-boot-testcontainers")
				implementation("org.testcontainers:testcontainers-postgresql")
			}

			targets {
				all {
					testTask.configure {
						shouldRunAfter("test")
					}
				}
			}
		}
	}
}

tasks.named("check") {
	dependsOn(testing.suites.named("integrationTest"))
}
