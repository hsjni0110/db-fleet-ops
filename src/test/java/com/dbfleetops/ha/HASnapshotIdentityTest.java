package com.dbfleetops.ha;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dbfleetops.ha.application.HAObservationService;
import com.dbfleetops.ha.domain.HAPolicy;
import com.dbfleetops.ha.domain.ObservationWindow;
import com.dbfleetops.topology.domain.DatabaseCluster;
import com.dbfleetops.topology.domain.InstanceDeployment;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class HASnapshotIdentityTest {
    @Autowired EntityManager em;
    @Autowired HAObservationService observations;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void changedTopologyInvalidatesPreviousPrimaryObservationWindow() {
        var cluster = cluster();
        var policy = HAPolicy.defaults(true);
        observations.issue(
                new HAObservationService.Target(
                        cluster.getId(),
                        cluster.getPrimaryInstanceId(),
                        "uuid",
                        "runtime",
                        "host",
                        1L,
                        1,
                        policy,
                        "user",
                        "password",
                        true),
                ObservationWindow.Path.DIRECT);
        assertThat(observations.snapshot(cluster.getId(), policy).paths()).isNotEmpty();
        cluster.promote("new-primary");
        assertThat(observations.snapshot(cluster.getId(), policy).paths()).isEmpty();
    }

    @Test
    void statusIdentifiesTopologyUsedForObservationEvaluation() throws Exception {
        var cluster = cluster();
        var body =
                json.readTree(
                        mvc.perform(get("/api/clusters/{id}/ha", cluster.getId()))
                                .andExpect(status().isOk())
                                .andReturn()
                                .getResponse()
                                .getContentAsString());
        assertThat(body.path("clusterId").asText()).isEqualTo(cluster.getId());
        assertThat(body.path("primaryInstanceId").asText())
                .isEqualTo(cluster.getPrimaryInstanceId());
        assertThat(body.path("topologyVersion").asLong()).isEqualTo(1);
        assertThat(java.time.Instant.parse(body.path("sampledAt").asText())).isNotNull();
    }

    private DatabaseCluster cluster() {
        var source =
                new InstanceDeployment(
                        UUID.randomUUID().toString(), "host", "mysql", "credential", 1L, 1L);
        var cluster = new DatabaseCluster(UUID.randomUUID().toString(), source, "reader", 1, 4);
        em.persist(cluster);
        return cluster;
    }
}
