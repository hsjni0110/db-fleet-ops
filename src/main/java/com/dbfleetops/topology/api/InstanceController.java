package com.dbfleetops.topology.api;

import com.dbfleetops.topology.application.InstanceProvisioningService;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
public class InstanceController {
    private final InstanceProvisioningService service;

    public InstanceController(InstanceProvisioningService service) {
        this.service = service;
    }

    public record Credential(String username, String password) {}

    public record Retire(String requestId, boolean retainVolume, String expectedState) {}

    /** 서비스 계정을 저장하고 비밀번호 대신 후속 구축 요청에 사용할 참조를 반환한다. */
    @PostMapping("/api/instance-credentials")
    public Map<String, String> credential(@RequestBody Credential input) {
        return Map.of("credentialRef", service.credential(input.username(), input.password()));
    }

    /** 구축을 비동기로 접수한다. 같은 요청 ID와 내용은 기존 결과를 반환하며 완료 여부는 조회한다. */
    @PostMapping("/api/instances")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public InstanceProvisioningService.View create(
            @RequestBody InstanceProvisioningService.Create input) {
        return service.create(input);
    }

    /** 구축 및 정리 작업의 현재 상태 목록을 반환한다. */
    @GetMapping("/api/instances")
    public List<InstanceProvisioningService.View> list() {
        return service.list();
    }

    /** 비동기 작업 상태를 포함한 인스턴스 정보를 반환한다. */
    @GetMapping("/api/instances/{id}")
    public InstanceProvisioningService.View get(@PathVariable String id) {
        return service.view(id);
    }

    /** 구축 대상 호스트와 자원 예산을 반환한다. */
    @GetMapping("/api/instance-hosts")
    public List<InstanceProvisioningService.HostView> hosts() {
        return service.hosts();
    }

    /** 구축에 허용된 이미지 프로필과 필요한 자원을 반환한다. */
    @GetMapping("/api/instance-profiles")
    public List<InstanceProvisioningService.ProfileView> profiles() {
        return service.profiles();
    }

    /** 볼륨 보존 정리를 비동기로 접수한다. 같은 요청 ID는 기존 결과를 반환하며 볼륨 삭제는 허용하지 않는다. */
    @PostMapping("/api/instances/{id}/retire")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public InstanceProvisioningService.View retire(
            @PathVariable String id, @RequestBody Retire input) {
        return service.retire(id, input.requestId(), input.retainVolume(), input.expectedState());
    }
}
