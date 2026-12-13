package com.dbfleetops.operation.workflow.adapter.integration;

import com.dbfleetops.operation.workflow.domain.OperationReservation;
import com.dbfleetops.topology.domain.ManagedHost;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.util.List;

/** 운영자가 지정한 추가 작업 예산을 현재 예약량과 함께 관리합니다. */
@RestController
@RequestMapping("/api/v1/hosts/{hostId}/budget")
public class HostBudgetController {
    private final EntityManager em;
    public HostBudgetController(EntityManager em) { this.em=em; }
    public record Budget(double cpu, long memoryBytes, long storageBytes) {}
    public record View(Budget budget, List<OperationReservation> reservations) {}
    @GetMapping @Transactional(readOnly=true)
    public View view(@PathVariable String hostId) {
        var host=requireHost(hostId);
        return new View(new Budget(host.getCpuBudget(),host.getMemoryBudgetBytes(),host.getStorageBudgetBytes()),reservations(hostId));
    }
    @PutMapping @Transactional
    public View configure(@PathVariable String hostId, @RequestBody Budget budget) {
        var host=em.find(ManagedHost.class,hostId,LockModeType.PESSIMISTIC_WRITE);
        if(host==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"호스트를 찾을 수 없습니다.");
        var current=reservations(hostId);
        if(current.stream().mapToDouble(OperationReservation::getCpu).sum()>budget.cpu()
                ||current.stream().mapToLong(OperationReservation::getMemoryBytes).reduce(0,Math::addExact)>budget.memoryBytes()
                ||current.stream().mapToLong(OperationReservation::getStorageBytes).reduce(0,Math::addExact)>budget.storageBytes())
            throw new ResponseStatusException(HttpStatus.CONFLICT,"현재 예약량보다 예산을 줄일 수 없습니다.");
        host.setBudget(budget.cpu(),budget.memoryBytes(),budget.storageBytes());
        return view(hostId);
    }
    private ManagedHost requireHost(String id) {
        var host=em.find(ManagedHost.class,id);
        if(host==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"호스트를 찾을 수 없습니다.");
        return host;
    }
    private List<OperationReservation> reservations(String id) {
        return em.createQuery("select r from OperationReservation r where r.hostId=:host",OperationReservation.class).setParameter("host",id).getResultList();
    }
}
