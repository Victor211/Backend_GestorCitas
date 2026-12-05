package com.victor.appointmentmanager.api.modules.platform.service.impl;

import com.victor.appointmentmanager.api.common.exception.BusinessException;
import com.victor.appointmentmanager.api.common.util.StringNormalizer;
import com.victor.appointmentmanager.api.modules.platform.dto.CreatePlatformBusinessRequest;
import com.victor.appointmentmanager.api.modules.platform.dto.PlatformBusinessListItemResponse;
import com.victor.appointmentmanager.api.modules.platform.dto.PlatformBusinessResponse;
import com.victor.appointmentmanager.api.modules.platform.service.PlatformBusinessService;
import com.victor.appointmentmanager.api.modules.users.entity.User;
import com.victor.appointmentmanager.api.modules.users.enums.UserRole;
import com.victor.appointmentmanager.api.modules.users.repository.UserRepository;
import com.victor.appointmentmanager.api.security.AuthenticatedUser;
import com.victor.appointmentmanager.api.security.CurrentUserProvider;
import com.victor.appointmentmanager.api.shared.entity.Business;
import com.victor.appointmentmanager.api.shared.enums.BusinessType;
import com.victor.appointmentmanager.api.shared.repository.BusinessRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Misma regla de alta que AuthServiceImpl.register (negocio + OWNER, email global único, zona horaria IANA,
 * BCrypt), pero sin iniciar sesión ni emitir JWT. AuthServiceImpl no se modifica a propósito.
 */
@Service
@RequiredArgsConstructor
public class PlatformBusinessServiceImpl implements PlatformBusinessService {

    private static final String DUPLICATE_EMAIL_MESSAGE = "Ya existe una cuenta registrada con ese email";
    private static final int MAX_PAGE_SIZE = 100;
    private static final Sort FIXED_SORT = Sort.by("name", "id");

    private final BusinessRepository businessRepository;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final CurrentUserProvider currentUserProvider;

    @Override
    @Transactional
    public PlatformBusinessResponse create(CreatePlatformBusinessRequest request) {
        // Defensa en profundidad: la regla ya se aplica en SecurityConfig y @PreAuthorize del controlador.
        AuthenticatedUser caller = currentUserProvider.getCurrentUser();
        if (caller.getRole() != UserRole.SUPER_ADMIN) {
            throw new AccessDeniedException("Solo un SUPER_ADMIN puede administrar negocios");
        }

        CreatePlatformBusinessRequest.BusinessData data = request.getBusiness();
        CreatePlatformBusinessRequest.OwnerData ownerData = request.getOwner();

        String ownerEmail = StringNormalizer.normalizeEmail(ownerData.getEmail());
        if (userRepository.existsByEmailIgnoreCase(ownerEmail)) {
            throw new BusinessException(DUPLICATE_EMAIL_MESSAGE);
        }

        ZoneId zoneId = parseZoneIdOrThrow(data.getTimezone());

        Business business = new Business();
        business.setName(data.getName().trim());
        business.setPhone(data.getPhone().trim());
        business.setEmail(StringNormalizer.blankToNull(data.getEmail()));
        business.setAddress(StringNormalizer.blankToNull(data.getAddress()));
        business.setTimezone(zoneId.getId());
        business.setBusinessType(BusinessType.orDefault(data.getBusinessType()));

        User owner = new User();
        owner.setFirstName(ownerData.getFirstName().trim());
        owner.setLastName(ownerData.getLastName().trim());
        owner.setEmail(ownerEmail);
        owner.setPassword(passwordEncoder.encode(ownerData.getPassword()));
        owner.setRole(UserRole.OWNER);
        owner.setActive(true);

        try {
            Business savedBusiness = businessRepository.saveAndFlush(business);
            owner.setBusiness(savedBusiness);
            User savedOwner = userRepository.saveAndFlush(owner);
            return toResponse(savedBusiness, savedOwner);
        } catch (DataIntegrityViolationException ex) {
            // Solicitud concurrente con el mismo email: la restricción única de la BD es la garantía final.
            // La excepción revierte toda la transacción, incluido el negocio.
            throw new BusinessException(DUPLICATE_EMAIL_MESSAGE);
        }
    }

    @Override
    @Transactional(readOnly = true)
    public Page<PlatformBusinessListItemResponse> findAll(Pageable pageable) {
        requireSuperAdmin();

        // Orden fijo: aceptar un sort del cliente permitiría ordenar por columnas arbitrarias.
        Pageable safePageable = PageRequest.of(
                pageable.getPageNumber(), Math.min(pageable.getPageSize(), MAX_PAGE_SIZE), FIXED_SORT);
        Page<Business> businesses = businessRepository.findAll(safePageable);
        if (businesses.isEmpty()) {
            return new PageImpl<>(List.of(), safePageable, businesses.getTotalElements());
        }

        // Dos consultas en total (negocios + OWNER de toda la página), sin N+1.
        List<Long> ids = businesses.getContent().stream().map(Business::getId).toList();
        Map<Long, List<PlatformBusinessListItemResponse.Owner>> ownersByBusiness = new HashMap<>();
        for (UserRepository.BusinessUserRow row : userRepository.findRowsByBusinessIdsAndRole(ids, UserRole.OWNER)) {
            ownersByBusiness.computeIfAbsent(row.getBusinessId(), key -> new ArrayList<>())
                    .add(new PlatformBusinessListItemResponse.Owner(
                            row.getId(), row.getFirstName(), row.getLastName(), row.getEmail(), row.getActive()));
        }

        return businesses.map(business -> new PlatformBusinessListItemResponse(
                business.getId(), business.getName(), business.getActive(), business.getBusinessType(), business.getCreatedAt(),
                ownersByBusiness.getOrDefault(business.getId(), List.of())));
    }

    private AuthenticatedUser requireSuperAdmin() {
        AuthenticatedUser caller = currentUserProvider.getCurrentUser();
        if (caller.getRole() != UserRole.SUPER_ADMIN) {
            throw new AccessDeniedException("Solo un SUPER_ADMIN puede administrar negocios");
        }
        return caller;
    }

    private ZoneId parseZoneIdOrThrow(String timezone) {
        try {
            return ZoneId.of(timezone.trim());
        } catch (DateTimeException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "La zona horaria indicada no es válida");
        }
    }

    private PlatformBusinessResponse toResponse(Business business, User owner) {
        return new PlatformBusinessResponse(
                business.getId(), business.getName(), business.getPhone(), business.getEmail(),
                business.getAddress(), business.getTimezone(), business.getBusinessType(), business.getActive(), business.getCreatedAt(),
                new PlatformBusinessResponse.Owner(owner.getId(), owner.getFirstName(), owner.getLastName(),
                        owner.getEmail(), owner.getRole(), owner.getActive()));
    }

}
