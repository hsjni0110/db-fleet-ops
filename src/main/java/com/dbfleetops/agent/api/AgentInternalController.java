package com.dbfleetops.agent.api;

import com.dbfleetops.agent.application.AgentService;
import com.dbfleetops.agent.dto.AgentHeartbeatRequest;
import com.dbfleetops.agent.dto.AgentHeartbeatResponse;
import com.dbfleetops.agent.dto.RegisterAgentRequest;
import com.dbfleetops.agent.dto.RegisterAgentResponse;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/v1/agents")
public class AgentInternalController {

        private final AgentService agentService;

        public AgentInternalController(AgentService agentService) {
                this.agentService = agentService;
        }

        /** 새 Agent를 등록하고 이후 인증에 사용할 ID와 토큰을 발급합니다. */
        @PostMapping("/register")
        public ResponseEntity<RegisterAgentResponse> register(
                        @RequestBody RegisterAgentRequest request) {
                return ResponseEntity.ok(agentService.register(request));
        }

        /** Agent 토큰을 검증한 뒤 마지막 생존 보고 시각과 상태를 갱신합니다. */
        @PostMapping("/{agentId}/heartbeats")
        public ResponseEntity<AgentHeartbeatResponse> heartbeat(@PathVariable Long agentId,
                        @RequestBody AgentHeartbeatRequest request) {
                return ResponseEntity.ok(agentService.heartbeat(agentId, request));
        }
}
