package tw.roadguard.aegis.service

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class SharedRouteReplayTest {
    @Test
    fun replaysSharedPassGateObservations() {
        val fixture = generateSequence(File(requireNotNull(System.getProperty("user.dir"))).absoluteFile) { it.parentFile }
            .map { File(it, "tests/fixtures/alert-replay.csv") }
            .first { it.isFile }
        val expectedPasses = mutableListOf<String>()
        val actualPasses = mutableListOf<String>()
        for (line in fixture.readLines().drop(1).filter { it.isNotBlank() }) {
            val columns = line.split(',')
            val target = columns[1]
            val expected = columns[6].toBooleanStrict()
            val actual = CameraAlertPolicy.isCameraPassedByVector(
                currentDist = columns[2].toDouble(),
                relAngleDeg = columns[3].toDouble(),
                minApproachedDist = columns[4].toDouble(),
                isFreewayOrElevated = columns[5].toBooleanStrict()
            )
            if (expected) expectedPasses += target
            if (actual) actualPasses += target
            assertEquals(line, expected, actual)
        }
        assertEquals(listOf("C1", "D1", "D2"), expectedPasses)
        assertEquals(expectedPasses, actualPasses)
    }
}
