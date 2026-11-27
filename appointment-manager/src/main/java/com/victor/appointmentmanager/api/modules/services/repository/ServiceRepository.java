package com.victor.appointmentmanager.api.modules.services.repository;

import com.victor.appointmentmanager.api.modules.services.entity.Service;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.Set;

public interface ServiceRepository extends JpaRepository<Service, Long> {

    Optional<Service> findByIdAndBusinessIdAndActiveTrue(Long id, Long businessId);

    long countByBusinessIdAndActiveTrue(Long businessId);

    Page<Service> findByBusinessIdAndNameContainingIgnoreCaseAndActiveTrue(Long businessId, String name,
                                                                            Pageable pageable);

    Optional<Service> findByIdAndBusinessId(Long id, Long businessId);

    /**
     * Lectura con bloqueo de escritura, en cualquier estado. En PostgreSQL un INSERT con FK hacia esta
     * fila (cita, asignación empleado-servicio) toma un bloqueo compartido sobre ella, así que el
     * bloqueo serializa la eliminación definitiva frente a esas altas concurrentes.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM Service s WHERE s.id = :id AND s.business.id = :businessId")
    Optional<Service> findByIdAndBusinessIdForUpdate(@Param("id") Long id, @Param("businessId") Long businessId);

    /**
     * Bloqueo compartido (FOR SHARE) en cualquier estado, para la creación de citas; ver
     * {@code EmployeeRepository#findByIdAndBusinessIdForShare}. Requiere transacción de escritura.
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT s FROM Service s WHERE s.id = :id AND s.business.id = :businessId")
    Optional<Service> findByIdAndBusinessIdForShare(@Param("id") Long id, @Param("businessId") Long businessId);

    Page<Service> findByBusinessIdAndNameContainingIgnoreCase(Long businessId, String name, Pageable pageable);

    Page<Service> findByBusinessIdAndNameContainingIgnoreCaseAndActiveFalse(Long businessId, String name,
                                                                             Pageable pageable);

    boolean existsByNameIgnoreCaseAndBusinessId(String name, Long businessId);

    List<Service> findAllByIdInAndBusinessIdAndActiveTrue(Set<Long> ids, Long businessId);

}
