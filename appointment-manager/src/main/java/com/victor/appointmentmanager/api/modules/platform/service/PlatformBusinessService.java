package com.victor.appointmentmanager.api.modules.platform.service;

import com.victor.appointmentmanager.api.modules.platform.dto.CreatePlatformBusinessRequest;
import com.victor.appointmentmanager.api.modules.platform.dto.PlatformBusinessListItemResponse;
import com.victor.appointmentmanager.api.modules.platform.dto.PlatformBusinessResponse;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

public interface PlatformBusinessService {

    PlatformBusinessResponse create(CreatePlatformBusinessRequest request);

    Page<PlatformBusinessListItemResponse> findAll(Pageable pageable);

}
