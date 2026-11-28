package com.victor.appointmentmanager.api.modules.customers.repository;

import com.victor.appointmentmanager.api.modules.customers.entity.Customer;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface CustomerRepository extends JpaRepository<Customer, Long> {

    Optional<Customer> findByIdAndBusinessIdAndActiveTrue(Long id, Long businessId);

    /** Cliente del negocio en cualquier estado (activo o inactivo). */
    Optional<Customer> findByIdAndBusinessId(Long id, Long businessId);

    /** Igual que la anterior con bloqueo de escritura; ver {@code ServiceRepository#findByIdAndBusinessIdForUpdate}. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM Customer c WHERE c.id = :id AND c.business.id = :businessId")
    Optional<Customer> findByIdAndBusinessIdForUpdate(@Param("id") Long id, @Param("businessId") Long businessId);

    long countByBusinessIdAndActiveTrue(Long businessId);

    Optional<Customer> findByBusinessIdAndPhoneAndActiveTrue(Long businessId, String phone);

    /**
     * Con bloqueo de escritura: su único llamador ({@code CustomerIdentityResolver#createFromName}, que es
     * transaccional) reactiva o actualiza la fila, así que debe serializarse con la eliminación definitiva
     * del cliente. Si esta lectura gana, la eliminación espera; si pierde, la fila ya no existe y se crea un
     * cliente nuevo en vez de resucitar uno borrado. Requiere transacción de escritura: no usarla en una
     * transacción {@code readOnly} (PostgreSQL rechaza SELECT ... FOR UPDATE en ese modo).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Customer> findByBusinessIdAndPhone(Long businessId, String phone);

    /**
     * Bloqueo compartido (SELECT ... FOR SHARE en PostgreSQL) que toda escritura de un {@code customer_id}
     * no nulo en conversaciones, mensajes o estados del bot debe tomar y mantener hasta su commit. Es
     * incompatible con el FOR UPDATE de {@link #findByIdAndBusinessIdForUpdate} (eliminación definitiva)
     * pero compatible con otros FOR SHARE, así que los bots no se serializan entre sí. Si el cliente ya
     * no existe devuelve vacío y el llamador no debe vincularlo. Requiere transacción de escritura.
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT c FROM Customer c WHERE c.id = :id AND c.business.id = :businessId")
    Optional<Customer> findByIdAndBusinessIdForShare(@Param("id") Long id, @Param("businessId") Long businessId);

    boolean existsByBusinessIdAndPhone(Long businessId, String phone);

    /**
     * Clientes (en cualquier estado) cuyo teléfono guardado, sin separadores, es una escritura
     * equivalente: {@code anyBusiness} vale siempre y {@code paraguayOnly} solo si el negocio es de
     * Paraguay (ver {@code PhoneNumbers}). Activos primero y, entre ellos, el más antiguo.
     */
    @Query("""
            SELECT c FROM Customer c
            WHERE c.business.id = :businessId
              AND (REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(c.phone,
                       ' ', ''), '+', ''), '-', ''), '(', ''), ')', ''), '.', '') IN :anyBusiness
                   OR (c.business.timezone = 'America/Asuncion'
                       AND REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(c.phone,
                           ' ', ''), '+', ''), '-', ''), '(', ''), ')', ''), '.', '') IN :paraguayOnly))
            ORDER BY c.active DESC, c.id ASC
            """)
    List<Customer> findByEquivalentPhone(@Param("businessId") Long businessId,
                                         @Param("anyBusiness") Collection<String> anyBusiness,
                                         @Param("paraguayOnly") Collection<String> paraguayOnly);

    @Query("""
            SELECT c FROM Customer c
            WHERE c.business.id = :businessId
              AND c.active = true
              AND (LOWER(c.firstName) LIKE LOWER(CONCAT('%', :name, '%'))
                   OR LOWER(c.lastName) LIKE LOWER(CONCAT('%', :name, '%')))
            """)
    Page<Customer> searchActiveByBusinessAndName(@Param("businessId") Long businessId,
                                                  @Param("name") String name,
                                                  Pageable pageable);

}
