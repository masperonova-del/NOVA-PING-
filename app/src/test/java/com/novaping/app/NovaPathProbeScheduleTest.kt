package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Test

class NovaPathProbeScheduleTest {
    @Test fun candidatesAreInterleavedForEachEndpointAndRound() {
        val schedule = NovaPathIntelligence.buildProbeSchedule(
            candidateCount = 2,
            endpoints = listOf("https://a.example/", "https://b.example/"),
            rounds = 2
        )

        assertEquals(
            listOf(
                PathProbeTask(0, "https://a.example/"),
                PathProbeTask(1, "https://a.example/"),
                PathProbeTask(0, "https://b.example/"),
                PathProbeTask(1, "https://b.example/"),
                PathProbeTask(0, "https://a.example/"),
                PathProbeTask(1, "https://a.example/"),
                PathProbeTask(0, "https://b.example/"),
                PathProbeTask(1, "https://b.example/")
            ),
            schedule
        )
    }

    @Test fun noCandidatesProducesNoProbeTasks() {
        assertEquals(
            emptyList<PathProbeTask>(),
            NovaPathIntelligence.buildProbeSchedule(
                candidateCount = 0,
                endpoints = listOf("https://a.example/"),
                rounds = 3
            )
        )
    }
}
