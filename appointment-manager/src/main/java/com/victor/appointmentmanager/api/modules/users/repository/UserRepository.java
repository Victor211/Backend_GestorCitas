package com.victor.appointmentmanager.api.modules.users.repository;

import com.victor.appointmentmanager.api.modules.users.entity.User;
import com.victor.appointmentmanager.api.modules.users.enums.UserRole;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

public interface UserRepository extends JpaRepository<User, Long> {

    @Query("SELECT u FROM User u JOIN FETCH u.business WHERE LOWER(u.email) = LOWER(:email)")
    Optional<User> findByEmailIgnoreCase(@Param("email") String email);

    boolean existsByEmailIgnoreCase(String email);

    @Query("SELECT u FROM User u JOIN FETCH u.business WHERE u.id = :id AND u.active = true")
    Optional<User> findByIdAndActiveTrue(@Param("id") Long id);

    @Query("SELECT u FROM User u WHERE u.id = :id AND u.business.id = :businessId")
    Optional<User> findByIdAndBusinessId(@Param("id") Long id, @Param("businessId") Long businessId);

    @Query(value = "SELECT u FROM User u WHERE u.business.id = :businessId",
            countQuery = "SELECT COUNT(u) FROM User u WHERE u.business.id = :businessId")
    Page<User> findAllByBusinessId(@Param("businessId") Long businessId, Pageable pageable);

    @Query("SELECT COUNT(u) FROM User u WHERE u.business.id = :businessId AND u.role = :role AND u.active = true")
    long countActiveByBusinessIdAndRole(@Param("businessId") Long businessId, @Param("role") UserRole role);

    /**
     * Usuarios de un rol en un conjunto de negocios, en una sola consulta (evita N+1). Solo proyecta campos no
     * sensibles: nunca password ni currentSessionId. Uso exclusivo de la plataforma (cruza negocios a propósito).
     */
    @Query("SELECT u.business.id AS businessId, u.id AS id, u.firstName AS firstName, u.lastName AS lastName, "
            + "u.email AS email, u.active AS active FROM User u "
            + "WHERE u.business.id IN :businessIds AND u.role = :role ORDER BY u.firstName, u.lastName, u.id")
    java.util.List<BusinessUserRow> findRowsByBusinessIdsAndRole(@Param("businessIds") java.util.Collection<Long> businessIds,
                                                                 @Param("role") UserRole role);

    interface BusinessUserRow {

        Long getBusinessId();

        Long getId();

        String getFirstName();

        String getLastName();

        String getEmail();

        Boolean getActive();

    }

    /**
     * Establece atómicamente la sesión vigente de un usuario activo (el último login gana). Es un UPDATE
     * en una sola sentencia: el bloqueo de fila de PostgreSQL serializa logins concurrentes, por lo que
     * solo el último en confirmar deja su sid almacenado. Devuelve 0 si el usuario no existe o está inactivo.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE User u SET u.currentSessionId = :sessionId WHERE u.id = :id AND u.active = true")
    int startSession(@Param("id") Long id, @Param("sessionId") String sessionId);

    /**
     * Cierra la sesión solo si sigue siendo la indicada: un logout tardío de una sesión antigua no
     * afecta a una sesión más nueva.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE User u SET u.currentSessionId = null WHERE u.id = :id AND u.currentSessionId = :sessionId")
    int endSession(@Param("id") Long id, @Param("sessionId") String sessionId);

}
