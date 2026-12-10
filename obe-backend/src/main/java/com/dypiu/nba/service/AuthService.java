package com.dypiu.nba.service;
import lombok.extern.slf4j.Slf4j;

import org.springframework.security.authentication.BadCredentialsException;
import com.dypiu.nba.audit.AuditAction;
import com.dypiu.nba.audit.ResourceType;
import com.dypiu.nba.dto.*;
import com.dypiu.nba.entity.User;
import com.dypiu.nba.entity.UserRole;
import com.dypiu.nba.exception.BadRequestException;
import com.dypiu.nba.repository.UserRepository;
import com.dypiu.nba.security.JwtTokenProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

import com.dypiu.nba.security.TokenRevocationService;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider tokenProvider;
    private final TokenRevocationService tokenRevocationService;
    private final EmailService emailService;
    private final AuditLogService auditLogService;

    private final java.security.SecureRandom secureRandom = new java.security.SecureRandom();

    // Single-use password reset tokens: SHA-256(token) -> username, expiring in 15 minutes
    private final Cache<String, String> passwordResetTokenCache = Caffeine.newBuilder()
            .expireAfterWrite(15, TimeUnit.MINUTES)
            .maximumSize(10_000)
            .build();

    // In-memory OTP session data structure
    @lombok.Value
    public static class OtpSession {
        String username;
        String otpCode;
        AtomicInteger attemptsRemaining;
    }

    // OTP sessions: loginSessionId (UUID) -> OtpSession, expiring in 5 minutes
    private final Cache<String, OtpSession> otpSessionCache = Caffeine.newBuilder()
            .expireAfterWrite(5, TimeUnit.MINUTES)
            .maximumSize(10_000)
            .build();

    @Transactional
    public AuthResponse login(LoginRequest request) {
        log.debug("[AuthService] login called");
        String rawIdentifier = request.getUsername() != null ? request.getUsername() : request.getEmail();
        if (rawIdentifier == null || rawIdentifier.isBlank()) {
            throw new BadCredentialsException("Username or email is required");
        }

        String rawPassword = request.getPassword();
        if (rawPassword == null || rawPassword.isBlank()) {
            throw new BadCredentialsException("Password is required");
        }

        // Clean & trim email or username input
        String identifier = rawIdentifier.trim();

        // 1. Check if user exists by email or username
        User user = userRepository.findByUsernameIgnoreCaseOrEmailIgnoreCase(identifier, identifier)
                .orElseGet(() -> userRepository.findByUsernameOrEmail(identifier, identifier)
                .orElseThrow(() -> new BadCredentialsException("Invalid email/username or password")));

        if (user.getIsActive() != null && !user.getIsActive()) {
            throw new BadRequestException("User account is deactivated");
        }

        // 2. Verify hashed password against database passwordHash
        if (!passwordEncoder.matches(rawPassword.trim(), user.getPasswordHash())) {
            throw new BadCredentialsException("Invalid email/username or password");
        }

        try {
            auditLogService.recordEvent(
                    com.dypiu.nba.audit.AuditAction.LOGIN,
                    com.dypiu.nba.audit.ResourceType.USER,
                    user.getId().toString(),
                    user.getId().toString(),
                    user.getRole() != null ? user.getRole().name() : "USER",
                    user.getName() != null ? user.getName() : user.getUsername(),
                    user.getEmail() != null ? user.getEmail() : "unknown",
                    null,
                    null,
                    null,
                    "SUCCESS",
                    "User logged in successfully",
                    java.util.Map.of("username", user.getUsername(), "role", user.getRole() != null ? user.getRole().name() : "USER"),
                    true
            );
        } catch (Exception e) {
            log.warn("[AuthService] Could not write audit log for login: {}", e.getMessage());
        }

        return buildAuthResponse(user);
    }

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        log.debug("[AuthService] register called");
        if (userRepository.existsByUsername(request.getUsername())) {
            throw new BadRequestException("Username is already taken");
        }
        if (userRepository.existsByEmail(request.getEmail())) {
            throw new BadRequestException("Email is already registered");
        }

        UserRole userRole = UserRole.FACULTY;
        if (request.getRole() != null) {
            try {
                userRole = UserRole.valueOf(request.getRole().toUpperCase());
            } catch (Exception ignored) {}
        }

        User user = User.builder()
                .username(request.getUsername())
                .email(request.getEmail())
                .passwordHash(passwordEncoder.encode(request.getPassword()))
                .name(request.getName() != null ? request.getName() : request.getUsername())
                .role(userRole)
                .isActive(true)
                .build();

        User savedUser = userRepository.save(user);
        return buildAuthResponse(savedUser);
    }

    @Transactional(readOnly = true)
    public AuthResponse refreshToken(RefreshTokenRequest request) {
        log.debug("[AuthService] refreshToken called");
        String refreshToken = request.getRefreshToken();
        if (refreshToken == null || !tokenProvider.validateRefreshToken(refreshToken) || tokenRevocationService.isRevoked(refreshToken)) {
            throw new BadRequestException("Invalid, expired, or revoked refresh token");
        }

        String username = tokenProvider.getUsernameFromJwt(refreshToken);
        java.util.Date issuedAt = tokenProvider.getIssuedAtFromJwt(refreshToken);
        if (tokenRevocationService.isUserTokenRevoked(username, issuedAt)) {
            throw new BadRequestException("Session credentials were invalidated. Please log in again.");
        }

        User user = userRepository.findByUsernameOrEmail(username, username)
                .orElseThrow(() -> new BadRequestException("User not found for refresh token"));

        if (user.getIsActive() != null && !user.getIsActive()) {
            throw new BadRequestException("User account is deactivated");
        }

        // Rotate: revoke the previously used refresh token to prevent replay
        tokenRevocationService.revokeToken(refreshToken);

        return buildAuthResponse(user);
    }

    public String requestPasswordReset(ForgotPasswordRequest request, jakarta.servlet.http.HttpServletRequest servletRequest) {
        log.debug("[AuthService] requestPasswordReset called");
        if (request == null || request.getEmail() == null || request.getEmail().isBlank()) {
            throw new BadRequestException("Email is required for password reset");
        }

        String clientIp = AuditLogService.extractClientIp(servletRequest);
        String userAgent = servletRequest != null ? servletRequest.getHeader("User-Agent") : null;
        String cleanEmail = request.getEmail().trim();

        Optional<User> userOpt = userRepository.findByUsernameIgnoreCaseOrEmailIgnoreCase(cleanEmail, cleanEmail);
        if (userOpt.isEmpty()) {
            userOpt = userRepository.findByUsernameOrEmail(cleanEmail, cleanEmail);
        }

        if (userOpt.isPresent()) {
            User user = userOpt.get();
            if (user.getIsActive() != null && user.getIsActive()) {
                // Generate cryptographically secure 256-bit URL-safe reset token
                byte[] randomBytes = new byte[32];
                secureRandom.nextBytes(randomBytes);
                String rawResetToken = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);

                // Store only SHA-256 hash in cache
                String tokenHash = tokenRevocationService.hashToken(rawResetToken);
                passwordResetTokenCache.put(tokenHash, user.getUsername());
                log.info("[AuthService] Generated password reset token for user (valid for 15 minutes)");

                // Dispatch branded password reset email
                emailService.sendPasswordResetEmail(user.getEmail(), user.getName(), rawResetToken);

                // Normal Audit Trail for IQAC
                Map<String, Object> successMeta = new LinkedHashMap<>();
                successMeta.put("email", user.getEmail());
                successMeta.put("username", user.getUsername());
                successMeta.put("ipAddress", clientIp);
                successMeta.put("status", "EMAIL_DISPATCHED");
                successMeta.put("userAgent", userAgent != null ? userAgent : "Unknown");

                auditLogService.recordEvent(
                        AuditAction.PASSWORD_RESET_REQUEST,
                        ResourceType.USER,
                        String.valueOf(user.getId()),
                        String.valueOf(user.getId()),
                        user.getRole() != null ? user.getRole().name() : "FACULTY",
                        user.getName(),
                        user.getEmail(),
                        clientIp,
                        userAgent,
                        "ACTIVE",
                        "RESET_LINK_SENT",
                        "Password reset link requested and email dispatched to " + user.getEmail() + " [IP: " + clientIp + "]",
                        successMeta,
                        true
                );
            } else {
                // Inactive user
                Map<String, Object> inactiveMeta = new LinkedHashMap<>();
                inactiveMeta.put("email", cleanEmail);
                inactiveMeta.put("ipAddress", clientIp);
                inactiveMeta.put("reason", "USER_INACTIVE");

                auditLogService.recordEvent(
                        AuditAction.PASSWORD_RESET_REQUEST,
                        ResourceType.USER,
                        cleanEmail,
                        null,
                        "USER",
                        "Inactive User",
                        cleanEmail,
                        clientIp,
                        userAgent,
                        "INACTIVE",
                        "BLOCKED",
                        "Password reset requested for inactive account: " + cleanEmail + " [IP: " + clientIp + "]",
                        inactiveMeta,
                        false
                );
            }
        } else {
            // Non-existent user
            Map<String, Object> notFoundMeta = new LinkedHashMap<>();
            notFoundMeta.put("email", cleanEmail);
            notFoundMeta.put("ipAddress", clientIp);
            notFoundMeta.put("reason", "USER_NOT_FOUND");

            auditLogService.recordEvent(
                    AuditAction.PASSWORD_RESET_REQUEST,
                    ResourceType.USER,
                    cleanEmail,
                    null,
                    "USER",
                    "Unknown User",
                    cleanEmail,
                    clientIp,
                    userAgent,
                    null,
                    "NOT_FOUND",
                    "Password reset requested for non-existent account: " + cleanEmail + " [IP: " + clientIp + "]",
                    notFoundMeta,
                    false
            );
        }

        // Generic response to prevent user enumeration attacks
        return "If an account with that email exists, a password reset token has been dispatched.";
    }

    public String requestPasswordReset(String email) {
        ForgotPasswordRequest req = new ForgotPasswordRequest();
        req.setEmail(email);
        return requestPasswordReset(req, null);
    }

    @Transactional
    public String resetPassword(ResetPasswordRequest request, jakarta.servlet.http.HttpServletRequest servletRequest) {
        log.debug("[AuthService] resetPassword with request called");
        if (request == null || request.getToken() == null || request.getToken().isBlank()) {
            throw new BadRequestException("Password reset token is required");
        }
        if (request.getNewPassword() == null || request.getNewPassword().trim().length() < 6) {
            throw new BadRequestException("New password must be at least 6 characters in length");
        }
        return resetPassword(request.getToken(), request.getNewPassword(), request, servletRequest);
    }

    @Transactional
    public String resetPassword(String token, String newPassword) {
        return resetPassword(token, newPassword, null, null);
    }

    @Transactional
    public String resetPassword(String token, String newPassword, ResetPasswordRequest request, jakarta.servlet.http.HttpServletRequest servletRequest) {
        log.debug("[AuthService] resetPassword called");
        if (token == null || token.isBlank()) {
            throw new BadRequestException("Password reset token is required");
        }
        if (newPassword == null || newPassword.trim().length() < 6) {
            throw new BadRequestException("New password must be at least 6 characters in length");
        }
        String cleanToken = token.trim();
        String tokenHash = tokenRevocationService.hashToken(cleanToken);
        String username = passwordResetTokenCache.getIfPresent(tokenHash);
        if (username == null) {
            throw new BadRequestException("Invalid or expired password reset token. Please request a new one.");
        }

        User user = userRepository.findByUsernameIgnoreCaseOrEmailIgnoreCase(username, username)
                .orElseGet(() -> userRepository.findByUsernameOrEmail(username, username)
                .orElseThrow(() -> new BadRequestException("User associated with token not found")));

        user.setPasswordHash(passwordEncoder.encode(newPassword.trim()));
        userRepository.save(user);

        // Invalidate single-use reset token and terminate all existing user sessions/tokens
        passwordResetTokenCache.invalidate(tokenHash);
        tokenRevocationService.revokeAllUserTokens(username);

        String clientIp = AuditLogService.extractClientIp(servletRequest);
        String userAgent = servletRequest != null ? servletRequest.getHeader("User-Agent") : null;

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("username", user.getUsername());
        meta.put("email", user.getEmail());
        meta.put("ipAddress", clientIp);
        meta.put("status", "PASSWORD_UPDATED");
        meta.put("userAgent", userAgent != null ? userAgent : "Unknown");

        auditLogService.recordEvent(
                AuditAction.PASSWORD_RESET,
                ResourceType.USER,
                String.valueOf(user.getId()),
                String.valueOf(user.getId()),
                user.getRole() != null ? user.getRole().name() : "FACULTY",
                user.getName(),
                user.getEmail(),
                clientIp,
                userAgent,
                "PASSWORD_RESET_TOKEN_CONSUMED",
                "PASSWORD_UPDATED",
                "Password reset completed successfully for " + user.getUsername() + " (" + user.getEmail() + ") [IP: " + clientIp + "]",
                meta,
                true
        );

        log.info("[AuthService] Successfully reset password, audited to IQAC, and revoked prior sessions for user: {}", username);
        return "Password reset successfully. Please login with your new credentials.";
    }

    public Map<String, String> generateOtpSession(String identifier) {
        if (identifier == null || identifier.isBlank()) {
            throw new BadRequestException("Username or email is required to generate OTP");
        }
        String cleanId = identifier.trim();
        User user = userRepository.findByUsernameIgnoreCaseOrEmailIgnoreCase(cleanId, cleanId)
                .orElseGet(() -> userRepository.findByUsernameOrEmail(cleanId, cleanId)
                .orElseThrow(() -> new BadRequestException("User not found: " + cleanId)));

        String loginSessionId = UUID.randomUUID().toString();
        // Generate unpredictable 6-digit numeric OTP using SecureRandom
        int randomCode = secureRandom.nextInt(1_000_000);
        String otpCode = String.format("%06d", randomCode);

        otpSessionCache.put(loginSessionId, new OtpSession(user.getUsername(), otpCode, new AtomicInteger(3)));
        log.info("[AuthService] Generated OTP session for user (valid for 5 minutes)");
        return Map.of("loginSessionId", loginSessionId, "message", "OTP generated and dispatched successfully");
    }

    @Transactional(readOnly = true)
    public AuthResponse verifyOtp(String loginSessionId, String code) {
        log.debug("[AuthService] verifyOtp called");
        if (loginSessionId == null || loginSessionId.isBlank()) {
            throw new BadRequestException("Login session ID is required for OTP verification");
        }
        if (code == null || code.isBlank()) {
            throw new BadRequestException("OTP code is required");
        }
        String cleanSession = loginSessionId.trim();
        OtpSession session = otpSessionCache.getIfPresent(cleanSession);
        if (session == null) {
            throw new BadRequestException("Invalid or expired verification session. Please request a new OTP.");
        }

        int remainingAttempts = session.getAttemptsRemaining().decrementAndGet();
        if (!session.getOtpCode().equals(code.trim())) {
            if (remainingAttempts <= 0) {
                otpSessionCache.invalidate(cleanSession);
                throw new BadRequestException("Verification session terminated due to excessive invalid attempts.");
            }
            throw new BadCredentialsException("Invalid verification code. Remaining attempts: " + remainingAttempts);
        }

        otpSessionCache.invalidate(cleanSession);
        User user = userRepository.findByUsernameIgnoreCaseOrEmailIgnoreCase(session.getUsername(), session.getUsername())
                .orElseGet(() -> userRepository.findByUsernameOrEmail(session.getUsername(), session.getUsername())
                .orElseThrow(() -> new BadRequestException("User not found for session: " + session.getUsername())));

        log.info("[AuthService] OTP verification successful for user: {}", user.getUsername());
        return buildAuthResponse(user);
    }

    public void logout(String accessToken, String refreshToken) {
        if (accessToken != null && !accessToken.isBlank()) {
            tokenRevocationService.revokeToken(accessToken.trim());
        }
        if (refreshToken != null && !refreshToken.isBlank()) {
            tokenRevocationService.revokeToken(refreshToken.trim());
        }
        log.info("[AuthService] User session successfully terminated and tokens revoked upon logout");
    }

    // Helper for testing internal token creation
    public String createTestPasswordResetToken(String username) {
        byte[] randomBytes = new byte[32];
        secureRandom.nextBytes(randomBytes);
        String rawResetToken = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
        String tokenHash = tokenRevocationService.hashToken(rawResetToken);
        passwordResetTokenCache.put(tokenHash, username);
        return rawResetToken;
    }

    public String createTestOtpSession(String username, String code) {
        String loginSessionId = UUID.randomUUID().toString();
        otpSessionCache.put(loginSessionId, new OtpSession(username, code, new AtomicInteger(3)));
        return loginSessionId;
    }

    private final com.dypiu.nba.repository.SchoolRepository schoolRepository;
    private final com.dypiu.nba.repository.DepartmentRepository departmentRepository;
    private final com.dypiu.nba.repository.MasterProgrammeRepository masterProgrammeRepository;
    private final com.dypiu.nba.repository.ProgrammeBatchRepository programmeBatchRepository;
    private final com.dypiu.nba.repository.ProgrammeBatchCourseRepository programmeBatchCourseRepository;
    private final com.dypiu.nba.repository.UserOrganizationalAssignmentRepository userOrganizationalAssignmentRepository;

    @Transactional(readOnly = true)
    public UserRolesResponseDto getAvailableRoles(java.security.Principal principal) {
        String identifier = principal != null ? principal.getName() : null;
        if (identifier == null || identifier.isBlank()) {
            throw new BadRequestException("Principal cannot be empty");
        }

        User user = userRepository.findByUsernameIgnoreCaseOrEmailIgnoreCase(identifier, identifier)
                .orElseGet(() -> userRepository.findByUsernameOrEmail(identifier, identifier)
                .orElseThrow(() -> new BadRequestException("User not found: " + identifier)));

        return getUserRolesAndProfiles(user);
    }

    @Transactional(readOnly = true)
    public UserRolesResponseDto getUserRolesAndProfiles(User user) {
        if (user == null) {
            return null;
        }

        String activeRole = resolveActiveRole(user);
        String activeSchoolId = resolveRequestScopeAttribute("ACTIVE_SCHOOL_OVERRIDE", user.getSchoolId());
        String activeDeptId = resolveRequestScopeAttribute("ACTIVE_DEPT_OVERRIDE", user.getDepartmentId());
        String activeProgId = resolveRequestScopeAttribute("ACTIVE_PROG_OVERRIDE", user.getMasterProgrammeId());

        List<String> rawRoles = user.getExplicitAssignedRoles();
        Set<String> explicitRoles = rawRoles.stream()
                .map(String::toUpperCase)
                .collect(Collectors.toSet());

        boolean hasExplicitRoles = !explicitRoles.isEmpty();

        boolean isIqacEligible = user.getRole() == UserRole.IQAC
                || (hasExplicitRoles && explicitRoles.contains("IQAC"));

        boolean isTrusteeEligible = user.getRole() == UserRole.TRUSTEE
                || (hasExplicitRoles && (explicitRoles.contains("TRUSTEE") || explicitRoles.contains("TRUSTY")));

        boolean isSpcEligible = user.getRole() == UserRole.SCHOOL_PROGRAMME_COORDINATOR
                || (hasExplicitRoles && (explicitRoles.contains("SCHOOL_PROGRAMME_COORDINATOR") || explicitRoles.contains("SCHOOL_COORDINATOR")));

        // Check contextual DB matches if not explicitly restricted
        List<com.dypiu.nba.entity.School> allSchools = schoolRepository.findAll();
        List<com.dypiu.nba.entity.School> directorSchools = allSchools.stream()
                .filter(s -> (s.getDirectorId() != null && Objects.equals(s.getDirectorId(), user.getId()))
                        || (s.getDirectorEmail() != null && s.getDirectorEmail().equalsIgnoreCase(user.getEmail()))
                        || (s.getDeanEmail() != null && s.getDeanEmail().equalsIgnoreCase(user.getEmail())))
                .collect(Collectors.toList());
        com.dypiu.nba.entity.School matchedSchool = !directorSchools.isEmpty() ? directorSchools.get(0) : allSchools.stream()
                .filter(s -> user.getSchoolId() != null && user.getSchoolId().equalsIgnoreCase(s.getId()))
                .findFirst().orElse(null);

        boolean isDirectorEligible = user.getRole() == UserRole.DIRECTOR
                || (hasExplicitRoles ? explicitRoles.contains("DIRECTOR") : !directorSchools.isEmpty());

        List<com.dypiu.nba.entity.Department> allDepts = departmentRepository.findAll();
        List<com.dypiu.nba.entity.Department> hodDepts = allDepts.stream()
                .filter(d -> (d.getHodEmail() != null && d.getHodEmail().equalsIgnoreCase(user.getEmail()))
                        || (d.getHodName() != null && d.getHodName().equalsIgnoreCase(user.getName()))
                        || (d.getHod() != null && d.getHod().equalsIgnoreCase(user.getName())))
                .collect(Collectors.toList());
        com.dypiu.nba.entity.Department matchedDept = !hodDepts.isEmpty() ? hodDepts.get(0) : allDepts.stream()
                .filter(d -> user.getDepartmentId() != null && user.getDepartmentId().equalsIgnoreCase(d.getId()))
                .findFirst().orElse(null);

        boolean isHodEligible = user.getRole() == UserRole.HOD
                || (hasExplicitRoles ? explicitRoles.contains("HOD") : !hodDepts.isEmpty());

        List<com.dypiu.nba.entity.ProgrammeBatch> allBatches = programmeBatchRepository.findAll();
        List<com.dypiu.nba.entity.ProgrammeBatch> matchedBatches = allBatches.stream()
                .filter(b -> (b.getCoordinatorEmail() != null && b.getCoordinatorEmail().equalsIgnoreCase(user.getEmail()))
                        || (b.getCoordinator() != null && b.getCoordinator().equalsIgnoreCase(user.getName()))
                        || (b.getCoordinatorId() != null && Objects.equals(b.getCoordinatorId(), user.getId()))
                        || (user.getMasterProgrammeId() != null && user.getMasterProgrammeId().equals(b.getMasterProgrammeId())))
                .collect(Collectors.toList());

        List<com.dypiu.nba.entity.MasterProgramme> allProgs = masterProgrammeRepository.findAll();
        List<com.dypiu.nba.entity.MasterProgramme> matchedProgs = allProgs.stream()
                .filter(p -> p.getDeletedAt() == null && (
                        (p.getCoordinatorEmail() != null && p.getCoordinatorEmail().equalsIgnoreCase(user.getEmail()))
                        || (p.getCoordinator() != null && p.getCoordinator().equalsIgnoreCase(user.getName()))
                        || (user.getMasterProgrammeId() != null && user.getMasterProgrammeId().equals(p.getId()))))
                .collect(Collectors.toList());

        boolean isPcEligible = user.getRole() == UserRole.PROGRAMME_COORDINATOR
                || (hasExplicitRoles
                        ? (explicitRoles.contains("PROGRAMME_COORDINATOR") || explicitRoles.contains("PC"))
                        : (!matchedBatches.isEmpty() || !matchedProgs.isEmpty()));

        List<com.dypiu.nba.entity.ProgrammeBatchCourse> courses = programmeBatchCourseRepository.findAll();
        int assignedCount = (int) courses.stream().filter(c -> c.getDeletedAt() == null && (
                (c.getCourseCoordinatorId() != null && Objects.equals(c.getCourseCoordinatorId(), user.getId()))
                || (c.getCourseCoordinatorName() != null && c.getCourseCoordinatorName().equalsIgnoreCase(user.getName()))
                || (c.getAssignedFaculty() != null && (c.getAssignedFaculty().contains(user.getEmail()) || c.getAssignedFaculty().contains(user.getName())))
        )).count();

        boolean isCcEligible = user.getRole() == UserRole.FACULTY
                || (hasExplicitRoles
                        ? (explicitRoles.contains("COURSE_COORDINATOR") || explicitRoles.contains("FACULTY") || explicitRoles.contains("CC"))
                        : (assignedCount > 0));

        List<UserProfileRoleDto> profiles = new ArrayList<>();
        Set<String> seenProfileKeys = new LinkedHashSet<>();

        // 1. IQAC Profile (Max 1)
        if (isIqacEligible) {
            boolean isCur = "IQAC".equalsIgnoreCase(activeRole);
            addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                    .role("IQAC")
                    .roleCode("IQAC")
                    .title("IQAC Administrator")
                    .displayName("IQAC Administrator")
                    .description("Institution-wide administrative & quality assurance authority")
                    .isActive(isCur)
                    .isCurrent(isCur)
                    .build());
        }

        // 1b. TRUSTEE Profile (Max 1)
        if (isTrusteeEligible) {
            boolean isCur = "TRUSTEE".equalsIgnoreCase(activeRole);
            addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                    .role("TRUSTEE")
                    .roleCode("TRUSTEE")
                    .title("Trustee / Board Member")
                    .displayName("Trustee")
                    .description("Institution-wide governance and observation")
                    .isActive(isCur)
                    .isCurrent(isCur)
                    .build());
        }

        List<com.dypiu.nba.entity.UserOrganizationalAssignment> orgAssignments = 
                userOrganizationalAssignmentRepository != null 
                        ? userOrganizationalAssignmentRepository.findByUserIdAndIsActiveTrue(user.getId()) 
                        : Collections.emptyList();

        if (!orgAssignments.isEmpty()) {
            for (com.dypiu.nba.entity.UserOrganizationalAssignment a : orgAssignments) {
                String role = a.getRole() != null ? a.getRole().toUpperCase() : "";
                if ("TRUSTEE".equals(role) || "TRUSTY".equals(role)) {
                    boolean isCur = "TRUSTEE".equalsIgnoreCase(activeRole);
                    addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                            .role("TRUSTEE")
                            .roleCode("TRUSTEE")
                            .title("Trustee / Board Member")
                            .displayName("Trustee")
                            .description("Institution-wide governance and observation")
                            .isActive(isCur)
                            .isCurrent(isCur)
                            .build());
                } else if ("SCHOOL_PROGRAMME_COORDINATOR".equals(role) || "SCHOOL_COORDINATOR".equals(role)) {
                    com.dypiu.nba.entity.School s = a.getSchoolId() != null ? schoolRepository.findById(a.getSchoolId()).orElse(null) : null;
                    String sName = s != null ? s.getName() : a.getSchoolId();
                    boolean isCur = "SCHOOL_PROGRAMME_COORDINATOR".equalsIgnoreCase(activeRole) && Objects.equals(activeSchoolId, a.getSchoolId());
                    addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                            .role("SCHOOL_PROGRAMME_COORDINATOR")
                            .roleCode("SCHOOL_PROGRAMME_COORDINATOR")
                            .title("School Programme Coordinator")
                            .displayName(sName != null ? "School Programme Coordinator (" + sName + ")" : "School Programme Coordinator")
                            .description("School-wide academic programme coordination & observation" + (sName != null ? " for " + sName : ""))
                            .schoolId(a.getSchoolId())
                            .schoolName(sName)
                            .isActive(isCur)
                            .isCurrent(isCur)
                            .build());
                } else if ("DIRECTOR".equals(role)) {
                    com.dypiu.nba.entity.School s = a.getSchoolId() != null ? schoolRepository.findById(a.getSchoolId()).orElse(null) : null;
                    String sName = s != null ? s.getName() : a.getSchoolId();
                    boolean isCur = "DIRECTOR".equalsIgnoreCase(activeRole) && Objects.equals(activeSchoolId, a.getSchoolId());
                    addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                            .role("DIRECTOR")
                            .roleCode("DIRECTOR")
                            .title("Director / Dean")
                            .displayName(sName != null ? "Director (" + sName + ")" : "Director / Dean")
                            .description("School-wide executive authority" + (sName != null ? " for " + sName : ""))
                            .schoolId(a.getSchoolId())
                            .schoolName(sName)
                            .isActive(isCur)
                            .isCurrent(isCur)
                            .build());
                } else if ("HOD".equals(role)) {
                    com.dypiu.nba.entity.Department d = a.getDepartmentId() != null ? departmentRepository.findById(a.getDepartmentId()).orElse(null) : null;
                    String dName = d != null ? d.getName() : a.getDepartmentId();
                    com.dypiu.nba.entity.School s = a.getSchoolId() != null ? schoolRepository.findById(a.getSchoolId()).orElse(null) : null;
                    String sName = s != null ? s.getName() : null;
                    boolean isCur = "HOD".equalsIgnoreCase(activeRole) && Objects.equals(activeDeptId, a.getDepartmentId());
                    addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                            .role("HOD")
                            .roleCode("HOD")
                            .title("Head of Department")
                            .displayName(dName != null ? "Head of Department (" + dName + ")" : "Head of Department")
                            .description("Department-wide curriculum and batch management" + (dName != null ? " for " + dName : ""))
                            .schoolId(a.getSchoolId())
                            .schoolName(sName)
                            .departmentId(a.getDepartmentId())
                            .departmentName(dName)
                            .isActive(isCur)
                            .isCurrent(isCur)
                            .build());
                } else if ("PROGRAMME_COORDINATOR".equals(role) || "PC".equals(role)) {
                    com.dypiu.nba.entity.MasterProgramme p = a.getMasterProgrammeId() != null ? masterProgrammeRepository.findById(a.getMasterProgrammeId()).orElse(null) : null;
                    String pName = p != null ? p.getName() : a.getMasterProgrammeId();
                    com.dypiu.nba.entity.Department d = a.getDepartmentId() != null ? departmentRepository.findById(a.getDepartmentId()).orElse(null) : null;
                    String dName = d != null ? d.getName() : null;
                    com.dypiu.nba.entity.School s = a.getSchoolId() != null ? schoolRepository.findById(a.getSchoolId()).orElse(null) : null;
                    String sName = s != null ? s.getName() : null;
                    boolean isCur = ("PROGRAMME_COORDINATOR".equalsIgnoreCase(activeRole) || "PC".equalsIgnoreCase(activeRole)) && Objects.equals(activeProgId, a.getMasterProgrammeId());
                    addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                            .role("PROGRAMME_COORDINATOR")
                            .roleCode("PROGRAMME_COORDINATOR")
                            .title("Programme Coordinator")
                            .displayName(pName != null ? "Programme Coordinator (" + pName + ")" : "Programme Coordinator")
                            .description("Programme batch target configuration & OBE attainment tracking")
                            .schoolId(a.getSchoolId())
                            .schoolName(sName)
                            .departmentId(a.getDepartmentId())
                            .departmentName(dName)
                            .masterProgrammeId(a.getMasterProgrammeId())
                            .masterProgrammeName(pName)
                            .isActive(isCur)
                            .isCurrent(isCur)
                            .build());
                } else if ("FACULTY".equals(role) || "COURSE_COORDINATOR".equals(role) || "CC".equals(role)) {
                    boolean roleMatches = "COURSE_COORDINATOR".equalsIgnoreCase(activeRole) || "FACULTY".equalsIgnoreCase(activeRole) || "CC".equalsIgnoreCase(activeRole);
                    boolean schoolMatches = a.getSchoolId() == null || activeSchoolId == null || Objects.equals(activeSchoolId, a.getSchoolId());
                    boolean deptMatches = a.getDepartmentId() == null || activeDeptId == null || Objects.equals(activeDeptId, a.getDepartmentId());
                    boolean isCur = roleMatches && schoolMatches && deptMatches;
                    com.dypiu.nba.entity.School s = a.getSchoolId() != null ? schoolRepository.findById(a.getSchoolId()).orElse(null) : null;
                    String sName = s != null ? s.getName() : null;
                    com.dypiu.nba.entity.Department d = a.getDepartmentId() != null ? departmentRepository.findById(a.getDepartmentId()).orElse(null) : null;
                    String dName = d != null ? d.getName() : null;
                    addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                            .role("COURSE_COORDINATOR")
                            .roleCode("COURSE_COORDINATOR")
                            .title("Course Coordinator")
                            .displayName("Course Coordinator / Faculty" + (sName != null ? " (" + sName + ")" : ""))
                            .description("Course outcomes, assessment targets, mark entry & course-level ATR")
                            .assignedCoursesCount(assignedCount)
                            .schoolId(a.getSchoolId())
                            .schoolName(sName)
                            .departmentId(a.getDepartmentId())
                            .departmentName(dName)
                            .masterProgrammeId(a.getMasterProgrammeId())
                            .isActive(isCur)
                            .isCurrent(isCur)
                            .build());
                }
            }
        }

        // Fallback / supplemental discovery for roles present on User entity or academic leadership tables
        // that are not yet represented in user_organizational_assignments
        if (isSpcEligible && !hasRoleInProfiles(profiles, "SCHOOL_PROGRAMME_COORDINATOR")) {
            String sId = matchedSchool != null ? matchedSchool.getId() : user.getSchoolId();
            String sName = matchedSchool != null ? matchedSchool.getName() : resolveSchoolName(sId);
            boolean isCur = "SCHOOL_PROGRAMME_COORDINATOR".equalsIgnoreCase(activeRole) && Objects.equals(activeSchoolId, sId);
            addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                    .role("SCHOOL_PROGRAMME_COORDINATOR")
                    .roleCode("SCHOOL_PROGRAMME_COORDINATOR")
                    .title("School Programme Coordinator")
                    .displayName(sName != null ? "School Programme Coordinator (" + sName + ")" : "School Programme Coordinator")
                    .description("School-wide academic programme coordination & observation" + (sName != null ? " for " + sName : ""))
                    .schoolId(sId)
                    .schoolName(sName)
                    .isActive(isCur)
                    .isCurrent(isCur)
                    .build());
        }

        if (isDirectorEligible) {
            if (!directorSchools.isEmpty()) {
                for (com.dypiu.nba.entity.School s : directorSchools) {
                    String sId = s.getId();
                    String sName = s.getName();
                    boolean isCur = "DIRECTOR".equalsIgnoreCase(activeRole) && Objects.equals(activeSchoolId, sId);
                    addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                            .role("DIRECTOR")
                            .roleCode("DIRECTOR")
                            .title("Director / Dean")
                            .displayName(sName != null ? "Director (" + sName + ")" : "Director / Dean")
                            .description("School-wide executive authority" + (sName != null ? " for " + sName : ""))
                            .schoolId(sId)
                            .schoolName(sName)
                            .isActive(isCur)
                            .isCurrent(isCur)
                            .build());
                }
            } else if (!hasRoleInProfiles(profiles, "DIRECTOR")) {
                String sId = matchedSchool != null ? matchedSchool.getId() : user.getSchoolId();
                String sName = matchedSchool != null ? matchedSchool.getName() : resolveSchoolName(sId);
                boolean isCur = "DIRECTOR".equalsIgnoreCase(activeRole) && Objects.equals(activeSchoolId, sId);
                addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                        .role("DIRECTOR")
                        .roleCode("DIRECTOR")
                        .title("Director / Dean")
                        .displayName(sName != null ? "Director (" + sName + ")" : "Director / Dean")
                        .description("School-wide executive authority" + (sName != null ? " for " + sName : ""))
                        .schoolId(sId)
                        .schoolName(sName)
                        .isActive(isCur)
                        .isCurrent(isCur)
                        .build());
            }
        }

        if (isHodEligible) {
            if (!hodDepts.isEmpty()) {
                for (com.dypiu.nba.entity.Department d : hodDepts) {
                    String dId = d.getId();
                    String dName = d.getName();
                    String sId = d.getSchoolId() != null ? d.getSchoolId() : user.getSchoolId();
                    String sName = resolveSchoolName(sId);
                    boolean isCur = "HOD".equalsIgnoreCase(activeRole) && Objects.equals(activeDeptId, dId);
                    addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                            .role("HOD")
                            .roleCode("HOD")
                            .title("Head of Department")
                            .displayName(dName != null ? "Head of Department (" + dName + ")" : "Head of Department")
                            .description("Department-wide curriculum and batch management" + (dName != null ? " for " + dName : ""))
                            .schoolId(sId)
                            .schoolName(sName)
                            .departmentId(dId)
                            .departmentName(dName)
                            .isActive(isCur)
                            .isCurrent(isCur)
                            .build());
                }
            } else if (!hasRoleInProfiles(profiles, "HOD")) {
                String dId = matchedDept != null ? matchedDept.getId() : user.getDepartmentId();
                String dName = matchedDept != null ? matchedDept.getName() : resolveDepartmentName(dId);
                String sId = matchedDept != null ? matchedDept.getSchoolId() : user.getSchoolId();
                String sName = resolveSchoolName(sId);
                boolean isCur = "HOD".equalsIgnoreCase(activeRole) && Objects.equals(activeDeptId, dId);
                addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                        .role("HOD")
                        .roleCode("HOD")
                        .title("Head of Department")
                        .displayName(dName != null ? "Head of Department (" + dName + ")" : "Head of Department")
                        .description("Department-wide curriculum and batch management" + (dName != null ? " for " + dName : ""))
                        .schoolId(sId)
                        .schoolName(sName)
                        .departmentId(dId)
                        .departmentName(dName)
                        .isActive(isCur)
                        .isCurrent(isCur)
                        .build());
            }
        }

        if (isPcEligible) {
            if (!matchedBatches.isEmpty() || !matchedProgs.isEmpty()) {
                for (com.dypiu.nba.entity.ProgrammeBatch b : matchedBatches) {
                    String mProgId = b.getMasterProgrammeId();
                    String mProgName = resolveMasterProgrammeName(mProgId);
                    String pBatchName = b.getName() != null ? b.getName() : mProgName;
                    String dId = mProgId != null
                            ? masterProgrammeRepository.findById(mProgId).map(com.dypiu.nba.entity.MasterProgramme::getDepartmentId).orElse(user.getDepartmentId())
                            : user.getDepartmentId();
                    String dName = resolveDepartmentName(dId);
                    String sId = dId != null
                            ? departmentRepository.findById(dId).map(com.dypiu.nba.entity.Department::getSchoolId).orElse(user.getSchoolId())
                            : user.getSchoolId();
                    String sName = resolveSchoolName(sId);
                    boolean isCur = ("PROGRAMME_COORDINATOR".equalsIgnoreCase(activeRole) || "PC".equalsIgnoreCase(activeRole))
                            && (mProgId == null || activeProgId == null || Objects.equals(activeProgId, mProgId));
                    addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                            .role("PROGRAMME_COORDINATOR")
                            .roleCode("PROGRAMME_COORDINATOR")
                            .title("Programme Coordinator")
                            .displayName(pBatchName != null ? "Programme Coordinator (" + pBatchName + ")" : "Programme Coordinator")
                            .description("Programme batch target configuration & OBE attainment tracking")
                            .schoolId(sId)
                            .schoolName(sName)
                            .departmentId(dId)
                            .departmentName(dName)
                            .masterProgrammeId(mProgId)
                            .masterProgrammeName(mProgName)
                            .programmeBatchId(b.getId())
                            .programmeBatchName(pBatchName)
                            .isActive(isCur)
                            .isCurrent(isCur)
                            .build());
                }
                for (com.dypiu.nba.entity.MasterProgramme p : matchedProgs) {
                    String mProgId = p.getId();
                    String mProgName = p.getName();
                    String dId = p.getDepartmentId() != null ? p.getDepartmentId() : user.getDepartmentId();
                    String dName = resolveDepartmentName(dId);
                    String sId = dId != null
                            ? departmentRepository.findById(dId).map(com.dypiu.nba.entity.Department::getSchoolId).orElse(user.getSchoolId())
                            : user.getSchoolId();
                    String sName = resolveSchoolName(sId);
                    boolean isCur = ("PROGRAMME_COORDINATOR".equalsIgnoreCase(activeRole) || "PC".equalsIgnoreCase(activeRole))
                            && (mProgId == null || activeProgId == null || Objects.equals(activeProgId, mProgId));
                    addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                            .role("PROGRAMME_COORDINATOR")
                            .roleCode("PROGRAMME_COORDINATOR")
                            .title("Programme Coordinator")
                            .displayName(mProgName != null ? "Programme Coordinator (" + mProgName + ")" : "Programme Coordinator")
                            .description("Programme batch target configuration & OBE attainment tracking")
                            .schoolId(sId)
                            .schoolName(sName)
                            .departmentId(dId)
                            .departmentName(dName)
                            .masterProgrammeId(mProgId)
                            .masterProgrammeName(mProgName)
                            .programmeBatchName(mProgName)
                            .isActive(isCur)
                            .isCurrent(isCur)
                            .build());
                }
            } else if (!hasRoleInProfiles(profiles, "PROGRAMME_COORDINATOR")) {
                String mProgId = user.getMasterProgrammeId();
                String mProgName = resolveMasterProgrammeName(mProgId);
                String dId = mProgId != null
                        ? masterProgrammeRepository.findById(mProgId).map(com.dypiu.nba.entity.MasterProgramme::getDepartmentId).orElse(user.getDepartmentId())
                        : user.getDepartmentId();
                String dName = resolveDepartmentName(dId);
                String sId = user.getSchoolId();
                if (sId == null && dId != null) {
                    sId = departmentRepository.findById(dId)
                            .map(com.dypiu.nba.entity.Department::getSchoolId)
                            .orElse(null);
                }
                String sName = resolveSchoolName(sId);
                boolean isCur = ("PROGRAMME_COORDINATOR".equalsIgnoreCase(activeRole) || "PC".equalsIgnoreCase(activeRole))
                        && (mProgId == null || activeProgId == null || Objects.equals(activeProgId, mProgId));
                addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                        .role("PROGRAMME_COORDINATOR")
                        .roleCode("PROGRAMME_COORDINATOR")
                        .title("Programme Coordinator")
                        .displayName(mProgName != null ? "Programme Coordinator (" + mProgName + ")" : "Programme Coordinator")
                        .description("Programme batch target configuration & OBE attainment tracking")
                        .schoolId(sId)
                        .schoolName(sName)
                        .departmentId(dId)
                        .departmentName(dName)
                        .masterProgrammeId(mProgId)
                        .masterProgrammeName(mProgName)
                        .programmeBatchName(mProgName)
                        .isActive(isCur)
                        .isCurrent(isCur)
                        .build());
            }
        }

        if (isCcEligible && !hasRoleInProfiles(profiles, "COURSE_COORDINATOR")) {
            boolean isCur = "COURSE_COORDINATOR".equalsIgnoreCase(activeRole) || "FACULTY".equalsIgnoreCase(activeRole) || "CC".equalsIgnoreCase(activeRole);
            String sId = user.getSchoolId();
            String sName = resolveSchoolName(sId);
            String dId = user.getDepartmentId();
            String dName = resolveDepartmentName(dId);
            addProfileIfAbsent(profiles, seenProfileKeys, UserProfileRoleDto.builder()
                    .role("COURSE_COORDINATOR")
                    .roleCode("COURSE_COORDINATOR")
                    .title("Course Coordinator")
                    .displayName("Course Coordinator / Faculty" + (sName != null ? " (" + sName + ")" : ""))
                    .description("Course outcomes, assessment targets, mark entry & course-level ATR")
                    .assignedCoursesCount(assignedCount)
                    .schoolId(sId)
                    .schoolName(sName)
                    .departmentId(dId)
                    .departmentName(dName)
                    .isActive(isCur)
                    .isCurrent(isCur)
                    .build());
        }

        // If no profiles discovered, at least include user's primary role (Max 1)
        if (profiles.isEmpty()) {
            profiles.add(UserProfileRoleDto.builder()
                    .role(user.getRole().name())
                    .roleCode(user.getRole().name())
                    .title(user.getRole().name())
                    .displayName(user.getRole().name())
                    .description("Default user profile")
                    .departmentId(user.getDepartmentId())
                    .schoolId(user.getSchoolId())
                    .isActive(true)
                    .isCurrent(true)
                    .build());
        }

        return UserRolesResponseDto.builder()
                .userId(user.getId())
                .username(user.getUsername())
                .email(user.getEmail())
                .name(user.getName())
                .primaryRole(user.getRole().name())
                .activeRole(activeRole)
                .profiles(profiles)
                .build();
    }

    @Transactional(readOnly = true)
    public AuthResponse switchRole(SwitchRoleRequestDto request, java.security.Principal principal) {
        String identifier = principal != null ? principal.getName() : null;
        if (identifier == null || identifier.isBlank()) {
            throw new BadRequestException("Principal cannot be empty");
        }

        User user = userRepository.findByUsernameIgnoreCaseOrEmailIgnoreCase(identifier, identifier)
                .orElseGet(() -> userRepository.findByUsernameOrEmail(identifier, identifier)
                .orElseThrow(() -> new BadRequestException("User not found: " + identifier)));

        String rawRole = request.getRole() != null ? request.getRole().trim().toUpperCase().replace("ROLE_", "") : null;
        if (rawRole == null || rawRole.isBlank()) {
            throw new BadRequestException("Role to switch to is required");
        }

        String targetRole = rawRole;
        if ("FACULTY".equals(targetRole)) {
            targetRole = "COURSE_COORDINATOR";
        }

        List<com.dypiu.nba.entity.UserOrganizationalAssignment> orgAssignments =
                userOrganizationalAssignmentRepository != null
                        ? userOrganizationalAssignmentRepository.findByUserIdAndIsActiveTrue(user.getId())
                        : Collections.emptyList();

        String schoolId = request.getSchoolId() != null && !request.getSchoolId().isBlank() ? request.getSchoolId().trim() : user.getSchoolId();
        String departmentId = request.getDepartmentId() != null && !request.getDepartmentId().isBlank() ? request.getDepartmentId().trim() : null;
        String masterProgrammeId = request.getMasterProgrammeId() != null && !request.getMasterProgrammeId().isBlank() ? request.getMasterProgrammeId().trim() : null;

        // If specific assignment matches targetSchool and targetRole, use its scoped department/programme
        if (!orgAssignments.isEmpty()) {
            for (com.dypiu.nba.entity.UserOrganizationalAssignment a : orgAssignments) {
                boolean matchRole = a.getRole() != null && (a.getRole().equalsIgnoreCase(targetRole)
                        || ("COURSE_COORDINATOR".equalsIgnoreCase(targetRole) && "FACULTY".equalsIgnoreCase(a.getRole()))
                        || ("FACULTY".equalsIgnoreCase(targetRole) && "COURSE_COORDINATOR".equalsIgnoreCase(a.getRole())));
                boolean matchSchool = (schoolId == null && a.getSchoolId() == null)
                        || (schoolId != null && schoolId.equalsIgnoreCase(a.getSchoolId()));

                if (matchRole && matchSchool) {
                    if (departmentId == null && a.getDepartmentId() != null) {
                        departmentId = a.getDepartmentId();
                    }
                    if (masterProgrammeId == null && a.getMasterProgrammeId() != null) {
                        masterProgrammeId = a.getMasterProgrammeId();
                    }
                    break;
                }
            }
        }

        // If DIRECTOR, IQAC, TRUSTEE, or SCHOOL_PROGRAMME_COORDINATOR, department and programme should be null to avoid cross-school bleed
        if ("DIRECTOR".equalsIgnoreCase(targetRole) || "IQAC".equalsIgnoreCase(targetRole) || "TRUSTEE".equalsIgnoreCase(targetRole) || "SCHOOL_PROGRAMME_COORDINATOR".equalsIgnoreCase(targetRole)) {
            departmentId = null;
            masterProgrammeId = null;
        }
        if ("TRUSTEE".equalsIgnoreCase(targetRole) || "IQAC".equalsIgnoreCase(targetRole)) {
            schoolId = null;
        } else if (departmentId == null && schoolId != null && schoolId.equalsIgnoreCase(user.getSchoolId())) {
            departmentId = user.getDepartmentId();
            if (masterProgrammeId == null) {
                masterProgrammeId = user.getMasterProgrammeId();
            }
        }

        if (("PROGRAMME_COORDINATOR".equalsIgnoreCase(targetRole) || "PC".equalsIgnoreCase(targetRole)) && (masterProgrammeId == null || masterProgrammeId.isBlank())) {
            if (user.getMasterProgrammeId() != null && !user.getMasterProgrammeId().isBlank()) {
                masterProgrammeId = user.getMasterProgrammeId();
            } else if (user.getEmail() != null) {
                List<com.dypiu.nba.entity.ProgrammeBatch> batches = programmeBatchRepository.findByCoordinatorEmailIgnoreCase(user.getEmail());
                if (batches != null && !batches.isEmpty()) {
                    for (com.dypiu.nba.entity.ProgrammeBatch b : batches) {
                        if (b.getMasterProgrammeId() != null && !b.getMasterProgrammeId().isBlank()) {
                            masterProgrammeId = b.getMasterProgrammeId();
                            break;
                        }
                    }
                }
                if (masterProgrammeId == null || masterProgrammeId.isBlank()) {
                    List<com.dypiu.nba.entity.MasterProgramme> progs = masterProgrammeRepository.findAll();
                    for (com.dypiu.nba.entity.MasterProgramme p : progs) {
                        if (p.getDeletedAt() == null && p.getCoordinatorEmail() != null && p.getCoordinatorEmail().trim().equalsIgnoreCase(user.getEmail().trim())) {
                            masterProgrammeId = p.getId();
                            if (departmentId == null) departmentId = p.getDepartmentId();
                            break;
                        }
                    }
                }
            }
        }

        String accessToken = tokenProvider.generateTokenForUser(user.getUsername(), targetRole, schoolId, departmentId, masterProgrammeId);
        String refreshToken = tokenProvider.generateRefreshToken(user.getUsername());

        return AuthResponse.builder()
                .token(accessToken)
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .tokenType("Bearer")
                .expiresIn(tokenProvider.getJwtExpirationInMs())
                .user(buildEnrichedAuthUserDto(user, targetRole, schoolId, departmentId, masterProgrammeId, request.getProgrammeBatchId()))
                .build();
    }

    private String resolveActiveRole(User user) {
        org.springframework.web.context.request.RequestAttributes attrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            String activeRole = (String) attrs.getAttribute("ACTIVE_ROLE_OVERRIDE", org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST);
            if (activeRole != null && !activeRole.isBlank()) {
                return activeRole.replace("ROLE_", "");
            }
        }
        org.springframework.security.core.Authentication auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getAuthorities() != null && !auth.getAuthorities().isEmpty()) {
            for (org.springframework.security.core.GrantedAuthority ga : auth.getAuthorities()) {
                String authStr = ga.getAuthority();
                if (authStr != null && authStr.startsWith("ROLE_")) {
                    return authStr.substring(5);
                }
            }
        }
        return user.getRole() != null ? user.getRole().name() : "FACULTY";
    }

    private String resolveRequestScopeAttribute(String attributeName, String fallbackValue) {
        org.springframework.web.context.request.RequestAttributes attrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            Object val = attrs.getAttribute(attributeName, org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST);
            if (val instanceof String str && !str.isBlank()) {
                return str.trim();
            }
        }
        return fallbackValue;
    }

    private void addProfileIfAbsent(List<UserProfileRoleDto> profiles, Set<String> seenKeys, UserProfileRoleDto candidate) {
        if (candidate == null || candidate.getRole() == null) {
            return;
        }
        String key = String.join("|",
                candidate.getRole().toUpperCase(),
                candidate.getSchoolId() != null ? candidate.getSchoolId() : "",
                candidate.getDepartmentId() != null ? candidate.getDepartmentId() : "",
                candidate.getMasterProgrammeId() != null ? candidate.getMasterProgrammeId() : ""
        );
        if (seenKeys.add(key)) {
            profiles.add(candidate);
        }
    }

    private boolean hasRoleInProfiles(List<UserProfileRoleDto> profiles, String targetRole) {
        if (targetRole == null || profiles == null) {
            return false;
        }
        return profiles.stream().anyMatch(p -> targetRole.equalsIgnoreCase(p.getRole()));
    }

    private String resolveSchoolName(String schoolId) {
        if (schoolId == null || schoolId.isBlank()) {
            return null;
        }
        return schoolRepository.findById(schoolId).map(com.dypiu.nba.entity.School::getName).orElse(schoolId);
    }

    private String resolveDepartmentName(String departmentId) {
        if (departmentId == null || departmentId.isBlank()) {
            return null;
        }
        return departmentRepository.findById(departmentId).map(com.dypiu.nba.entity.Department::getName).orElse(departmentId);
    }

    private String resolveMasterProgrammeName(String masterProgrammeId) {
        if (masterProgrammeId == null || masterProgrammeId.isBlank()) {
            return null;
        }
        return masterProgrammeRepository.findById(masterProgrammeId).map(com.dypiu.nba.entity.MasterProgramme::getName).orElse(masterProgrammeId);
    }

    private AuthResponse buildAuthResponse(User user) {
        UserRolesResponseDto rolesDto = getUserRolesAndProfiles(user);
        UserProfileRoleDto highestProfile = (rolesDto != null && rolesDto.getProfiles() != null && !rolesDto.getProfiles().isEmpty())
                ? rolesDto.getProfiles().get(0)
                : null;

        String activeRole = highestProfile != null ? highestProfile.getRole() : (user.getRole() != null ? user.getRole().name() : "FACULTY");
        String schoolId = (highestProfile != null && highestProfile.getSchoolId() != null) ? highestProfile.getSchoolId() : user.getSchoolId();
        String departmentId = (highestProfile != null && highestProfile.getDepartmentId() != null) ? highestProfile.getDepartmentId() : user.getDepartmentId();
        String masterProgrammeId = (highestProfile != null && highestProfile.getMasterProgrammeId() != null) ? highestProfile.getMasterProgrammeId() : user.getMasterProgrammeId();
        String programmeBatchId = highestProfile != null ? highestProfile.getProgrammeBatchId() : null;

        String accessToken = tokenProvider.generateTokenForUser(user.getUsername(), activeRole, schoolId, departmentId, masterProgrammeId);
        String refreshToken = tokenProvider.generateRefreshToken(user.getUsername());

        return AuthResponse.builder()
                .token(accessToken)
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .tokenType("Bearer")
                .expiresIn(tokenProvider.getJwtExpirationInMs())
                .user(buildEnrichedAuthUserDto(user, activeRole, schoolId, departmentId, masterProgrammeId, programmeBatchId))
                .build();
    }

    private AuthResponse.UserDto buildEnrichedAuthUserDto(User user, String role, String schoolId, String departmentId, String masterProgrammeId, String programmeBatchId) {
        List<com.dypiu.nba.entity.UserOrganizationalAssignment> orgAssignments =
                userOrganizationalAssignmentRepository != null
                        ? userOrganizationalAssignmentRepository.findByUserIdAndIsActiveTrue(user.getId())
                        : Collections.emptyList();

        Map<String, String> schoolIdToName = new LinkedHashMap<>();
        for (com.dypiu.nba.entity.UserOrganizationalAssignment a : orgAssignments) {
            if (a.getSchoolId() != null) {
                String sName = schoolRepository.findById(a.getSchoolId()).map(com.dypiu.nba.entity.School::getName).orElse(a.getSchoolId());
                schoolIdToName.put(a.getSchoolId(), sName);
            }
        }
        if (schoolIdToName.isEmpty() && user.getSchoolId() != null) {
            String sName = schoolRepository.findById(user.getSchoolId()).map(com.dypiu.nba.entity.School::getName).orElse(user.getSchoolId());
            schoolIdToName.put(user.getSchoolId(), sName);
        }

        List<Map<String, String>> schoolsList = new ArrayList<>();
        for (Map.Entry<String, String> entry : schoolIdToName.entrySet()) {
            schoolsList.add(Map.of("id", entry.getKey(), "name", entry.getValue()));
        }

        Set<String> allRoles = new LinkedHashSet<>();
        allRoles.addAll(user.getRoleList());
        for (com.dypiu.nba.entity.UserOrganizationalAssignment a : orgAssignments) {
            if (a.getRole() != null) {
                allRoles.add(a.getRole().toUpperCase());
            }
        }
        if (allRoles.isEmpty()) {
            allRoles.add(role != null ? role : (user.getRole() != null ? user.getRole().name() : "FACULTY"));
        }

        List<UserOrganizationalAssignmentDto> assignmentDtos = new ArrayList<>();
        for (com.dypiu.nba.entity.UserOrganizationalAssignment a : orgAssignments) {
            String assignSchoolName = a.getSchoolId() != null ? schoolIdToName.get(a.getSchoolId()) : null;
            String assignDeptName = a.getDepartmentId() != null ? departmentRepository.findById(a.getDepartmentId()).map(com.dypiu.nba.entity.Department::getName).orElse(a.getDepartmentId()) : null;
            String assignProgName = a.getMasterProgrammeId() != null ? masterProgrammeRepository.findById(a.getMasterProgrammeId()).map(com.dypiu.nba.entity.MasterProgramme::getName).orElse(a.getMasterProgrammeId()) : null;
            assignmentDtos.add(UserOrganizationalAssignmentDto.builder()
                    .id(a.getId())
                    .userId(a.getUserId())
                    .role(a.getRole())
                    .schoolId(a.getSchoolId())
                    .schoolName(assignSchoolName)
                    .departmentId(a.getDepartmentId())
                    .departmentName(assignDeptName)
                    .masterProgrammeId(a.getMasterProgrammeId())
                    .masterProgrammeName(assignProgName)
                    .isActive(a.getIsActive())
                    .build());
        }

        String sName = schoolId != null ? schoolRepository.findById(schoolId).map(com.dypiu.nba.entity.School::getName).orElse(schoolId) : null;
        String dName = departmentId != null ? departmentRepository.findById(departmentId).map(com.dypiu.nba.entity.Department::getName).orElse(departmentId) : user.getDepartment();
        String pName = masterProgrammeId != null ? masterProgrammeRepository.findById(masterProgrammeId).map(com.dypiu.nba.entity.MasterProgramme::getName).orElse(masterProgrammeId) : user.getProgramme();

        return AuthResponse.UserDto.builder()
                .id(user.getId())
                .name(user.getName())
                .email(user.getEmail())
                .username(user.getUsername())
                .role(role)
                .roles(new ArrayList<>(allRoles))
                .schoolId(schoolId)
                .schoolName(sName)
                .departmentId(departmentId)
                .departmentName(dName)
                .masterProgrammeId(masterProgrammeId)
                .masterProgrammeName(pName)
                .programmeBatchId(programmeBatchId)
                .department(dName)
                .programme(pName)
                .schools(schoolsList)
                .schoolIds(new ArrayList<>(schoolIdToName.keySet()))
                .schoolNames(new ArrayList<>(schoolIdToName.values()))
                .assignments(assignmentDtos)
                .build();
    }

}
