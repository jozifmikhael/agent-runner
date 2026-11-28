plugins {
	java
	`java-test-fixtures`
	`jvm-test-suite`
	id("org.springframework.boot") version "4.2.0"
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
	// implementation, not runtimeOnly: RunQueueListener uses PGConnection.getNotifications.
	implementation("org.postgresql:postgresql")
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
