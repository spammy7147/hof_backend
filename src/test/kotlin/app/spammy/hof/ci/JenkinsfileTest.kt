package app.spammy.hof.ci

import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JenkinsfileTest {
    private val source = Path.of("Jenkinsfile").readText()

	@Test
	fun `Jenkins keeps the time limit needed by the full backend test suite`() {
		assertTrue(source.contains("timeout(time: 150, unit: 'MINUTES')"))
	}

    @Test
    fun `Jenkins pushes Jib image to Zot and deploys to 202 via Docker Compose`() {
        listOf(
            "checkout scm",
            "zot-jenkins-credentials",
            "hof-deploy-ssh",
            "registry.spammy.app",
            "./gradlew jib",
            "DEPLOY_HOST = '192.168.50.202'",
            "DEPLOY_DIR = '/docker/hof'",
            "StrictHostKeyChecking=yes",
            "docker compose -f compose.backend.yml --env-file .env.backend pull",
            "docker compose -f compose.backend.yml --env-file .env.backend up -d --wait",
        ).forEach { required -> assertTrue(source.contains(required), required) }
    }

    @Test
    fun `Jenkins no longer streams tar images or runs custom python replacement`() {
        listOf(
            "jibBuildTar",
            "docker load",
            "deploy_backend.py",
        ).forEach { forbidden -> assertFalse(source.contains(forbidden), forbidden) }
    }
}
