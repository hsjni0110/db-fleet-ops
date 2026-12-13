package com.dbfleetops.topology.api;

import com.dbfleetops.topology.application.InstanceProvisioningService;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import java.util.Map;

@RestController
public class InstanceController {
    private final InstanceProvisioningService service;
    public InstanceController(InstanceProvisioningService service) {this.service=service;}
    public record Credential(String username,String password) {}
    @PostMapping("/api/instance-credentials")
    public Map<String,String> credential(@RequestBody Credential input) {return Map.of("credentialRef",service.credential(input.username(),input.password()));}
    @PostMapping("/api/instances") @ResponseStatus(HttpStatus.ACCEPTED)
    public InstanceProvisioningService.View create(@RequestBody InstanceProvisioningService.Create input) {return service.create(input);}
    @GetMapping("/api/instances") public Object list() {return service.list();}
    @GetMapping("/api/instances/{id}") public Object get(@PathVariable String id) {return service.view(id);}
    @GetMapping("/api/instance-hosts") public Object hosts() {return service.hosts();}
    @GetMapping("/api/instance-profiles") public Object profiles() {return service.profiles();}
    public record Retire(String requestId,boolean retainVolume,String expectedState) {}
    @PostMapping("/api/instances/{id}/retire") @ResponseStatus(HttpStatus.ACCEPTED)
    public Object retire(@PathVariable String id,@RequestBody Retire input) {return service.retire(id,input.requestId(),input.retainVolume(),input.expectedState());}
}
