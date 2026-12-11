package com.dbfleetops.policy.api;

import com.dbfleetops.policy.application.ConfigurationProfileService;
import com.dbfleetops.policy.domain.ConfigurationEngineType;
import com.dbfleetops.policy.dto.AddConfigurationProfileParameterRequest;
import com.dbfleetops.policy.dto.ConfigurationProfileParameterResponse;
import com.dbfleetops.policy.dto.ConfigurationProfileResponse;
import com.dbfleetops.policy.dto.CreateConfigurationProfileRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/configuration-profiles")
public class ConfigurationProfileController {

    private final ConfigurationProfileService profileService;

    public ConfigurationProfileController(ConfigurationProfileService profileService) {
        this.profileService = profileService;
    }

    /** 설정 기준과 엔진 정보를 등록하고 생성된 프로필을 반환합니다. 실제 DB 설정은 변경하지 않습니다. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ConfigurationProfileResponse createProfile(
            @RequestBody CreateConfigurationProfileRequest request) {
        return profileService.createProfile(request);
    }

    /** 설정 기준 목록을 조회합니다. engineType을 지정하면 해당 엔진의 기준만 반환합니다. */
    @GetMapping
    public List<ConfigurationProfileResponse> getProfiles(
            @RequestParam(required = false) ConfigurationEngineType engineType) {
        return profileService.getProfiles(engineType);
    }

    /** 프로필 ID에 해당하는 설정 기준을 조회합니다. */
    @GetMapping("/{profileId}")
    public ConfigurationProfileResponse getProfile(@PathVariable Long profileId) {
        return profileService.getProfile(profileId);
    }

    /** 저장된 설정 기준을 활성화합니다. 대상 DB에 설정을 적용하는 요청은 별도입니다. */
    @PostMapping("/{profileId}/activate")
    public ConfigurationProfileResponse activateProfile(@PathVariable Long profileId) {
        return profileService.activateProfile(profileId);
    }

    /** 설정 기준을 비활성화하고 변경된 상태를 반환합니다. */
    @PostMapping("/{profileId}/deactivate")
    public ConfigurationProfileResponse deactivateProfile(@PathVariable Long profileId) {
        return profileService.deactivateProfile(profileId);
    }

    /** 프로필에 비교할 설정 항목과 기준값을 추가합니다. */
    @PostMapping("/{profileId}/parameters")
    @ResponseStatus(HttpStatus.CREATED)
    public ConfigurationProfileParameterResponse addParameter(@PathVariable Long profileId,
            @RequestBody AddConfigurationProfileParameterRequest request) {
        return profileService.addParameter(profileId, request);
    }

    /** 프로필에 등록된 설정 항목과 기준값을 조회합니다. */
    @GetMapping("/{profileId}/parameters")
    public List<ConfigurationProfileParameterResponse> getParameters(@PathVariable Long profileId) {
        return profileService.getParameters(profileId);
    }
}
