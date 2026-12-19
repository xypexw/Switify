package com.github.peacockxt.service.user;

import com.github.peacockxt.dto.request.LoginRequest;
import com.github.peacockxt.dto.response.TokenResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.UserSessionRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheUser;
import com.github.peacockxt.models.User;
import com.github.peacockxt.models.constant.UserStatus;
import com.github.peacockxt.repository.implementation.UserRepository;
import com.github.peacockxt.security.JwtService;
import com.github.peacockxt.service.provider.UserProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class UserLoginService {

    private static final int ACCESS_TOKEN_EXP = 900_000;
    private static final int REFRESH_TOKEN_EXP = 604_800_000;

    private final UserRepository userRepository;
    private final UserSessionRedisDao userSessionRedisDao;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public TokenResponse login(LoginRequest request) {
        if (request == null
                || request.username() == null || request.username().isBlank()
                || request.password() == null || request.password().isBlank()) {
            throw AppException.unauthorized("Invalid username or password");
        }

        User user = userRepository.getUserByUserName(request.username());

        if (user == null || user.getPassword() == null
                || !passwordEncoder.matches(request.password(), user.getPassword())) {
            throw AppException.unauthorized("Invalid username or password");
        }

        if (isAccountBlocked(user.getStatus())) {
            throw AppException.forbidden("Account is locked or disabled");
        }

        String accessToken = jwtService.generateAccessToken(user.getUserId(), user.getUserName(), user.getSystemRole(), ACCESS_TOKEN_EXP);
        String refreshToken = jwtService.generateRefreshToken(user.getUserId(), REFRESH_TOKEN_EXP);

        CacheUser cacheUser = UserProvider.toCacheUser(user);
        userSessionRedisDao.saveUserProfile(user.getUserId(), cacheUser);
        userSessionRedisDao.saveSessionToken(user.getUserId(), accessToken);
        userSessionRedisDao.saveRefreshToken(user.getUserId(), refreshToken);

        return TokenResponse.builder()
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .build();
    }

    public TokenResponse refresh(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw AppException.forbidden("Refresh token is invalid or expired");
        }

        String userIdStr = userSessionRedisDao.getUserIdByRefreshToken(refreshToken);
        if (userIdStr == null) {
            throw AppException.forbidden("Refresh token is invalid or expired");
        }

        Long userId = Long.parseLong(userIdStr);
        User user = userRepository.getUserByUserId(userId);
        if (user == null) {
            throw AppException.forbidden("User does not exist");
        }

        if (isAccountBlocked(user.getStatus())) {
            throw AppException.forbidden("Account is locked or disabled");
        }

        String newAccessToken = jwtService.generateAccessToken(user.getUserId(), user.getUserName(), user.getSystemRole(), ACCESS_TOKEN_EXP);
        userSessionRedisDao.saveSessionToken(userId, newAccessToken);

        return TokenResponse.builder()
                .accessToken(newAccessToken)
                .refreshToken(refreshToken)
                .build();
    }

    private boolean isAccountBlocked(String status) {
        return UserStatus.isBlocked(status);
    }
}
