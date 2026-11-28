package com.victor.appointmentmanager.api.modules.employees.repository;

import com.victor.appointmentmanager.api.modules.employees.entity.Employee;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface EmployeeRepository extends JpaRepository<Employee, Long> {

    Optional<Employee> findByIdAndBusinessIdAndActiveTrue(Long id, Long businessId);

    long countByBusinessIdAndActiveTrue(Long businessId);

    Page<Employee> findByBusinessIdAndFirstNameContainingIgnoreCaseAndActiveTrue(Long businessId, String firstName,
                                                                                  Pageable pageable);

    Optional<Employee> findByIdAndBusinessId(Long id, Long businessId);

    /**
     * Bloqueo de escritura en cualquier estado. Lo usan la creación y reprogramación de citas (para que
     * dos operaciones no tomen el mismo horario) y la eliminación definitiva del empleado. Requiere
     * transacción de escritura.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM Employee e WHERE e.id = :id AND e.business.id = :businessId")
    Optional<Employee> findByIdAndBusinessIdForUpdate(@Param("id") Long id, @Param("businessId") Long businessId);

    /** True si el servicio está asignado a cualquier empleado del negocio, activo o inactivo. */
    @Query("""
            SELECT COUNT(e) > 0 FROM Employee e JOIN e.services s
            WHERE e.business.id = :businessId AND s.id = :serviceId
            """)
    boolean existsByBusinessIdAndAssignedServiceId(@Param("businessId") Long businessId,
                                                    @Param("serviceId") Long serviceId);

    Page<Employee> findByBusinessIdAndFirstNameContainingIgnoreCase(Long businessId, String firstName,
                                                                     Pageable pageable);

    Page<Employee> findByBusinessIdAndFirstNameContainingIgnoreCaseAndActiveFalse(Long businessId, String firstName,
                                                                                   Pageable pageable);

    boolean existsByPhoneAndBusinessId(String phone, Long businessId);

}
