package com.dypiu.nba.security;

import com.dypiu.nba.entity.User;
import com.dypiu.nba.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Centralized backend service to securely resolve the authenticated user's organizational scope.
 *
 * The scope is ALWAYS resolved directly from the authenticated User entity in the database.
 * Frontend query parameters (such as ?schoolId=...) are never trusted for scope resolution.
 * Scope resolution is cached in HTTP request attributes to eliminate duplicate DB lookups.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CurrentUserScopeService {

    private static final String REQUEST_SCOPE_ATTRIBUTE = "CACHED_CURRENT_USER_SCOPE";
    private static final String REQUEST_USER_ATTRIBUTE = "CACHED_CURRENT_USER_ENTITY";

    private final UserRepository userRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.dypiu.nba.repository.UserOrganizationalAssignmentRepository userOrganizationalAssignmentRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.dypiu.nba.repository.MasterProgrammeRepository masterProgrammeRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.dypiu.nba.repository.ProgrammeBatchRepository programmeBatchRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.dypiu.nba.repository.DepartmentRepository departmentRepository;

    /**
     * Resolves the CurrentUserScope from the active Spring SecurityContext.
     * Caches the resolved scope for the lifetime of the HTTP request to prevent repeated DB roundtrips.
     *
     * @return Immutable CurrentUserScope containing verified user and scope metadata.
     * @throws ResponseStatusException HTTP 401 if unauthenticated or user record not found; HTTP 403 if deactivated.
     */
    @Transactional(readOnly = true, noRollbackFor = ResponseStatusException.class)
    public CurrentUserScope getCurrentUserScope() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            CurrentUserScope cached = (CurrentUserScope) attrs.getAttribute(REQUEST_SCOPE_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
            if (cached != null) {
                return cached;
            }
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        CurrentUserScope scope = resolveScopeFromAuthentication(authentication);
        if (attrs != null && scope != null) {
            attrs.setAttribute(REQUEST_SCOPE_ATTRIBUTE, scope, RequestAttributes.SCOPE_REQUEST);
        }
        return scope;
    }

    /**
     * Resolves the CurrentUserScope using an injected Principal or falls back to SecurityContext.
     *
     * @param principal Principal injected into controller method.
     * @return Immutable CurrentUserScope.
     */
    @Transactional(readOnly = true, noRollbackFor = ResponseStatusException.class)
    public CurrentUserScope getCurrentUserScope(Principal principal) {
        if (principal != null && principal.getName() != null && !principal.getName().isBlank()) {
            RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
            if (attrs != null) {
                CurrentUserScope cached = (CurrentUserScope) attrs.getAttribute(REQUEST_SCOPE_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
                if (cached != null && (principal.getName().equalsIgnoreCase(cached.getUsername()) || principal.getName().equalsIgnoreCase(cached.getEmail()))) {
                    return cached;
                }
            }
            CurrentUserScope scope = resolveScopeByIdentifier(principal.getName());
            if (attrs != null && scope != null) {
                attrs.setAttribute(REQUEST_SCOPE_ATTRIBUTE, scope, RequestAttributes.SCOPE_REQUEST);
            }
            return scope;
        }
        return getCurrentUserScope();
    }

    /**
     * Resolves the CurrentUserScope from an explicit Authentication object.
     *
     * @param authentication Authentication from Spring Security.
     * @return Immutable CurrentUserScope.
     */
    @Transactional(readOnly = true, noRollbackFor = ResponseStatusException.class)
    public CurrentUserScope getCurrentUserScope(Authentication authentication) {
        return resolveScopeFromAuthentication(authentication);
    }

    /**
     * Retrieves the active User entity for the current authenticated principal.
     * Caches the resolved entity for the lifetime of the HTTP request.
     *
     * @return Managed User entity.
     * @throws ResponseStatusException HTTP 401 if unauthenticated or user not found.
     */
    @Transactional(readOnly = true, noRollbackFor = ResponseStatusException.class)
    public User getCurrentUser() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            User cached = (User) attrs.getAttribute(REQUEST_USER_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
            if (cached != null) {
                return cached;
            }
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        User user = resolveUserFromAuthentication(authentication);
        if (attrs != null && user != null) {
            attrs.setAttribute(REQUEST_USER_ATTRIBUTE, user, RequestAttributes.SCOPE_REQUEST);
        }
        return user;
    }

    /**
     * Converts a known User entity into an immutable CurrentUserScope.
     *
     * @param user User entity.
     * @return CurrentUserScope instance.
     */
    public CurrentUserScope fromUser(User user) {
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User entity is null");
        }

        com.dypiu.nba.entity.UserRole effectiveRole = user.getRole();
        String effectiveSchoolId = user.getSchoolId();
        String effectiveDepartmentId = user.getDepartmentId();
        String effectiveMasterProgrammeId = user.getMasterProgrammeId();

        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            String activeRoleStr = (String) attrs.getAttribute("ACTIVE_ROLE_OVERRIDE", RequestAttributes.SCOPE_REQUEST);
            if (activeRoleStr != null && !activeRoleStr.isBlank()) {
                effectiveRole = mapStringToUserRole(activeRoleStr, user.getRole());
            }
            String activeSchool = (String) attrs.getAttribute("ACTIVE_SCHOOL_OVERRIDE", RequestAttributes.SCOPE_REQUEST);
            if (activeSchool != null && !activeSchool.isBlank()) {
                effectiveSchoolId = activeSchool;
            }
            String activeDept = (String) attrs.getAttribute("ACTIVE_DEPT_OVERRIDE", RequestAttributes.SCOPE_REQUEST);
            if (activeDept != null && !activeDept.isBlank()) {
                effectiveDepartmentId = activeDept;
            }
            String activeProg = (String) attrs.getAttribute("ACTIVE_PROG_OVERRIDE", RequestAttributes.SCOPE_REQUEST);
            if (activeProg != null && !activeProg.isBlank()) {
                effectiveMasterProgrammeId = activeProg;
            }
        }

        // Dynamically resolve assigned masterProgrammeId if role is PROGRAMME_COORDINATOR and scope is missing
        if (effectiveRole == com.dypiu.nba.entity.UserRole.PROGRAMME_COORDINATOR && (effectiveMasterProgrammeId == null || effectiveMasterProgrammeId.isBlank())) {
            // 1. Try finding from user_organizational_assignments
            if (userOrganizationalAssignmentRepository != null && user.getId() != null) {
                List<com.dypiu.nba.entity.UserOrganizationalAssignment> assignments =
                        userOrganizationalAssignmentRepository.findByUserIdAndIsActiveTrue(user.getId());
                if (assignments != null) {
                    for (com.dypiu.nba.entity.UserOrganizationalAssignment a : assignments) {
                        if (a.getMasterProgrammeId() != null && !a.getMasterProgrammeId().isBlank()) {
                            String r = a.getRole();
                            if (r != null && (r.equalsIgnoreCase("PROGRAMME_COORDINATOR") || r.equalsIgnoreCase("PC"))) {
                                effectiveMasterProgrammeId = a.getMasterProgrammeId();
                                if (effectiveDepartmentId == null) effectiveDepartmentId = a.getDepartmentId();
                                if (effectiveSchoolId == null) effectiveSchoolId = a.getSchoolId();
                                break;
                            }
                        }
                    }
                }
            }

            // 2. Try finding from programme batches where user is coordinator
            if ((effectiveMasterProgrammeId == null || effectiveMasterProgrammeId.isBlank()) && programmeBatchRepository != null) {
                if (user.getEmail() != null && !user.getEmail().isBlank()) {
                    List<com.dypiu.nba.entity.ProgrammeBatch> batches = programmeBatchRepository.findByCoordinatorEmailIgnoreCaseAndDeletedAtIsNull(user.getEmail().trim());
                    if (batches != null && !batches.isEmpty()) {
                        for (com.dypiu.nba.entity.ProgrammeBatch b : batches) {
                            if (b.getMasterProgrammeId() != null && !b.getMasterProgrammeId().isBlank()) {
                                effectiveMasterProgrammeId = b.getMasterProgrammeId();
                                break;
                            }
                        }
                    }
                }
                if ((effectiveMasterProgrammeId == null || effectiveMasterProgrammeId.isBlank()) && user.getId() != null) {
                    List<com.dypiu.nba.entity.ProgrammeBatch> batches = programmeBatchRepository.findByCoordinatorIdAndDeletedAtIsNull(user.getId());
                    if (batches != null && !batches.isEmpty()) {
                        for (com.dypiu.nba.entity.ProgrammeBatch b : batches) {
                            if (b.getMasterProgrammeId() != null && !b.getMasterProgrammeId().isBlank()) {
                                effectiveMasterProgrammeId = b.getMasterProgrammeId();
                                break;
                            }
                        }
                    }
                }
            }

            // 3. Try finding from master programmes where user is coordinator
            if ((effectiveMasterProgrammeId == null || effectiveMasterProgrammeId.isBlank()) && masterProgrammeRepository != null) {
                if (user.getEmail() != null && !user.getEmail().isBlank()) {
                    List<com.dypiu.nba.entity.MasterProgramme> progs = masterProgrammeRepository.findByDeletedAtIsNull();
                    if (progs != null) {
                        for (com.dypiu.nba.entity.MasterProgramme p : progs) {
                            if (p.getCoordinatorEmail() != null && p.getCoordinatorEmail().trim().equalsIgnoreCase(user.getEmail().trim())) {
                                effectiveMasterProgrammeId = p.getId();
                                if (effectiveDepartmentId == null) effectiveDepartmentId = p.getDepartmentId();
                                break;
                            }
                        }
                    }
                }
            }
        }

        return CurrentUserScope.builder()
                .userId(user.getId())
                .username(user.getUsername())
                .email(user.getEmail())
                .name(user.getName())
                .role(effectiveRole)
                .schoolId(effectiveSchoolId)
                .departmentId(effectiveDepartmentId)
                .masterProgrammeId(effectiveMasterProgrammeId)
                .build();
    }

    private com.dypiu.nba.entity.UserRole mapStringToUserRole(String roleStr, com.dypiu.nba.entity.UserRole fallback) {
        if (roleStr == null || roleStr.isBlank()) return fallback;
        String clean = roleStr.toUpperCase().replace("ROLE_", "").trim();
        if (clean.equals("COURSE_COORDINATOR") || clean.equals("CC") || clean.equals("FACULTY") || clean.equals("TEACHER")) {
            return com.dypiu.nba.entity.UserRole.FACULTY;
        }
        if (clean.equals("PROGRAMME_COORDINATOR") || clean.equals("PC") || clean.equals("COORDINATOR")) {
            return com.dypiu.nba.entity.UserRole.PROGRAMME_COORDINATOR;
        }
        if (clean.equals("HOD") || clean.equals("HEAD_OF_DEPARTMENT")) {
            return com.dypiu.nba.entity.UserRole.HOD;
        }
        if (clean.equals("DIRECTOR") || clean.equals("DEAN")) {
            return com.dypiu.nba.entity.UserRole.DIRECTOR;
        }
        if (clean.equals("IQAC") || clean.equals("ADMIN")) {
            return com.dypiu.nba.entity.UserRole.IQAC;
        }
        if (clean.equals("TRUSTEE") || clean.equals("TRUSTY")) {
            return com.dypiu.nba.entity.UserRole.TRUSTEE;
        }
        if (clean.equals("SCHOOL_PROGRAMME_COORDINATOR") || clean.equals("SCHOOL_COORDINATOR") || clean.equals("SCHOOL PROGRAMME COORDINATOR")) {
            return com.dypiu.nba.entity.UserRole.SCHOOL_PROGRAMME_COORDINATOR;
        }
        try {
            return com.dypiu.nba.entity.UserRole.valueOf(clean);
        } catch (Exception e) {
            return fallback;
        }
    }

    private CurrentUserScope resolveScopeFromAuthentication(Authentication authentication) {
        User user = resolveUserFromAuthentication(authentication);
        return fromUser(user);
    }

    private User resolveUserFromAuthentication(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated() || "anonymousUser".equals(authentication.getPrincipal())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "No authenticated user found in security context");
        }

        String identifier = authentication.getName();
        if (identifier == null || identifier.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authenticated principal has empty identifier");
        }

        return resolveUserByIdentifier(identifier);
    }

    private CurrentUserScope resolveScopeByIdentifier(String identifier) {
        User user = resolveUserByIdentifier(identifier);
        return fromUser(user);
    }

    private User resolveUserByIdentifier(String identifier) {
        String cleanIdentifier = identifier.trim();
        User user = userRepository.findByUsernameIgnoreCaseOrEmailIgnoreCase(cleanIdentifier, cleanIdentifier)
                .orElseGet(() -> userRepository.findByUsernameOrEmail(cleanIdentifier, cleanIdentifier)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                        "Authenticated user not found in database for identifier: " + cleanIdentifier)));

        if (user.getIsActive() != null && !user.getIsActive()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "User account is deactivated: " + cleanIdentifier);
        }

        return user;
    }

    /**
     * Returns all department IDs the HOD is authorized to access within their active school scope.
     */
    public List<String> getAuthorizedHodDepartmentIds(CurrentUserScope scope) {
        if (scope == null || !scope.isHod()) {
            return Collections.emptyList();
        }
        Set<String> candidateDeptIds = new LinkedHashSet<>();
        if (scope.getDepartmentId() != null && !scope.getDepartmentId().isBlank()) {
            candidateDeptIds.add(scope.getDepartmentId().trim());
        }
        if (userOrganizationalAssignmentRepository != null && scope.getUserId() != null) {
            List<com.dypiu.nba.entity.UserOrganizationalAssignment> assignments =
                    userOrganizationalAssignmentRepository.findByUserIdAndIsActiveTrue(scope.getUserId());
            if (assignments != null) {
                for (com.dypiu.nba.entity.UserOrganizationalAssignment a : assignments) {
                    if (a.getRole() != null && "HOD".equalsIgnoreCase(a.getRole().trim())
                            && a.getDepartmentId() != null && !a.getDepartmentId().isBlank()) {
                        candidateDeptIds.add(a.getDepartmentId().trim());
                    }
                }
            }
        }
        if (departmentRepository != null && scope.getEmail() != null && !scope.getEmail().isBlank()) {
            List<com.dypiu.nba.entity.Department> hodDepts = departmentRepository.findByHodEmailIgnoreCase(scope.getEmail().trim());
            if (hodDepts != null) {
                for (com.dypiu.nba.entity.Department d : hodDepts) {
                    if (d.getId() != null && !d.getId().isBlank()) {
                        candidateDeptIds.add(d.getId().trim());
                    }
                }
            }
        }
        if (!scope.hasSchoolScope() || departmentRepository == null || candidateDeptIds.isEmpty()) {
            return new ArrayList<>(candidateDeptIds);
        }
        String activeSchoolId = scope.getSchoolId().trim();
        List<String> scopedDeptIds = new ArrayList<>();
        for (String deptId : candidateDeptIds) {
            com.dypiu.nba.entity.Department dept = departmentRepository.findById(deptId).orElse(null);
            if (dept != null && dept.getSchoolId() != null && activeSchoolId.equalsIgnoreCase(dept.getSchoolId().trim())) {
                scopedDeptIds.add(deptId);
            }
        }
        return scopedDeptIds;
    }

    /**
     * Checks whether an HOD scope is authorized for the given departmentId via
     * active JWT/user scope, active organizational assignments, or Department.hodEmail,
     * strictly within the HOD's active school scope.
     */
    public boolean isHodAuthorizedForDepartment(CurrentUserScope scope, String departmentId) {
        if (scope == null || !scope.isHod() || departmentId == null || departmentId.isBlank()) {
            return false;
        }
        String targetDeptId = departmentId.trim();
        return getAuthorizedHodDepartmentIds(scope).stream()
                .anyMatch(d -> targetDeptId.equalsIgnoreCase(d));
    }

    /**
     * Returns all masterProgrammeIds the Programme Coordinator is authorized to access
     * within their active school scope.
     */
    public List<String> getAuthorizedProgrammeIds(CurrentUserScope scope) {
        if (scope == null || !scope.isProgrammeCoordinator()) {
            return Collections.emptyList();
        }
        Set<String> candidateProgIds = new LinkedHashSet<>();
        if (scope.getMasterProgrammeId() != null && !scope.getMasterProgrammeId().isBlank()) {
            candidateProgIds.add(scope.getMasterProgrammeId().trim());
        }
        if (userOrganizationalAssignmentRepository != null && scope.getUserId() != null) {
            List<com.dypiu.nba.entity.UserOrganizationalAssignment> assignments =
                    userOrganizationalAssignmentRepository.findByUserIdAndIsActiveTrue(scope.getUserId());
            if (assignments != null) {
                for (com.dypiu.nba.entity.UserOrganizationalAssignment a : assignments) {
                    if (a.getRole() != null
                            && ("PROGRAMME_COORDINATOR".equalsIgnoreCase(a.getRole().trim())
                            || "PC".equalsIgnoreCase(a.getRole().trim()))
                            && a.getMasterProgrammeId() != null && !a.getMasterProgrammeId().isBlank()) {
                        candidateProgIds.add(a.getMasterProgrammeId().trim());
                    }
                }
            }
        }
        if (programmeBatchRepository != null) {
            if (scope.getEmail() != null && !scope.getEmail().isBlank()) {
                List<com.dypiu.nba.entity.ProgrammeBatch> batches =
                        programmeBatchRepository.findByCoordinatorEmailIgnoreCaseAndDeletedAtIsNull(scope.getEmail().trim());
                if (batches != null) {
                    for (com.dypiu.nba.entity.ProgrammeBatch b : batches) {
                        if (b.getMasterProgrammeId() != null && !b.getMasterProgrammeId().isBlank()) {
                            candidateProgIds.add(b.getMasterProgrammeId().trim());
                        }
                    }
                }
            }
            if (scope.getUserId() != null) {
                List<com.dypiu.nba.entity.ProgrammeBatch> batches =
                        programmeBatchRepository.findByCoordinatorIdAndDeletedAtIsNull(scope.getUserId());
                if (batches != null) {
                    for (com.dypiu.nba.entity.ProgrammeBatch b : batches) {
                        if (b.getMasterProgrammeId() != null && !b.getMasterProgrammeId().isBlank()) {
                            candidateProgIds.add(b.getMasterProgrammeId().trim());
                        }
                    }
                }
            }
        }
        if (masterProgrammeRepository != null && scope.getEmail() != null && !scope.getEmail().isBlank()) {
            List<com.dypiu.nba.entity.MasterProgramme> progs = masterProgrammeRepository.findByDeletedAtIsNull();
            if (progs != null) {
                for (com.dypiu.nba.entity.MasterProgramme p : progs) {
                    if (p.getCoordinatorEmail() != null
                            && p.getCoordinatorEmail().trim().equalsIgnoreCase(scope.getEmail().trim())
                            && p.getId() != null && !p.getId().isBlank()) {
                        candidateProgIds.add(p.getId().trim());
                    }
                }
            }
        }
        if (!scope.hasSchoolScope() || masterProgrammeRepository == null || departmentRepository == null || candidateProgIds.isEmpty()) {
            return new ArrayList<>(candidateProgIds);
        }
        String activeSchoolId = scope.getSchoolId().trim();
        List<String> scopedProgIds = new ArrayList<>();
        for (String progId : candidateProgIds) {
            com.dypiu.nba.entity.MasterProgramme prog = masterProgrammeRepository.findById(progId).orElse(null);
            if (prog != null && prog.getDepartmentId() != null) {
                com.dypiu.nba.entity.Department dept = departmentRepository.findById(prog.getDepartmentId()).orElse(null);
                if (dept != null && dept.getSchoolId() != null && activeSchoolId.equalsIgnoreCase(dept.getSchoolId().trim())) {
                    scopedProgIds.add(progId);
                }
            }
        }
        return scopedProgIds;
    }

    /**
     * Checks whether a Programme Coordinator scope is authorized for the given masterProgrammeId
     * strictly within their active school scope.
     */
    public boolean isProgrammeCoordinatorAuthorizedForProgramme(CurrentUserScope scope, String masterProgrammeId) {
        if (scope == null || !scope.isProgrammeCoordinator() || masterProgrammeId == null || masterProgrammeId.isBlank()) {
            return false;
        }
        String targetProgId = masterProgrammeId.trim();
        return getAuthorizedProgrammeIds(scope).stream()
                .anyMatch(p -> targetProgId.equalsIgnoreCase(p));
    }
}
