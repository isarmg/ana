import XCTest
@testable import Ana

final class AccountLoginTests: XCTestCase {
    func testPasswordsArePassedUnmodifiedAndDeviceIsReused() async throws {
        let credentials = try AccountLogin(server: " https://backup.example.com/ ", username: " test-user ", password: " password ")
        let expected = LoginResponse(bearerToken: "test-token", accountId: UUID(), deviceId: UUID())
        let response = try await credentials.authenticate(previousDevice: expected.deviceId, prepareSession: {}) {
            url, username, password, device in
            XCTAssertEqual(url.absoluteString, "https://backup.example.com/")
            XCTAssertEqual(username, "test-user")
            XCTAssertEqual(password, " password ")
            XCTAssertEqual(device, expected.deviceId)
            return expected
        }
        XCTAssertEqual(response.accountId, expected.accountId)
        XCTAssertEqual(response.bearerToken, expected.bearerToken)
    }

    func testUnwritableCredentialsPreventServerLogin() async throws {
        let login = try AccountLogin(server: "https://backup.example.com", username: "user", password: "password")
        do {
            _ = try await login.authenticate(previousDevice: nil,
                prepareSession: { throw CoordinatorFailure.message("安全存储不可用") }) { _, _, _, _ in
                XCTFail("Storage failure must stop login before the server issues a token")
                return LoginResponse(bearerToken: "test-token", accountId: UUID(), deviceId: UUID())
            }
            XCTFail("Unwritable credentials must not report successful login")
        } catch { XCTAssertEqual(error.localizedDescription, "安全存储不可用") }
    }

    func testRememberedDevicesAreScopedByOriginAndUsername() throws {
        var state = AccountState()
        let first = AccountDevice(server: "https://BACKUP.example.com:443", username: "first", accountId: UUID(), deviceId: UUID())
        let another = AccountDevice(server: "https://backup.example.com", username: "another", accountId: UUID(), deviceId: UUID())
        state.signIn(AccountSession(device: first, bearerToken: "first-token"))
        state.signIn(AccountSession(device: another, bearerToken: "new-token"))
        let previousLogin = try AccountLogin(server: "https://backup.example.com/", username: "FIRST", password: "password")
        XCTAssertEqual(state.rememberedDevice(for: previousLogin)?.deviceId, first.deviceId)
        let anotherLogin = try AccountLogin(server: "https://backup.example.com/", username: "ANOTHER", password: "password")
        XCTAssertEqual(state.rememberedDevice(for: anotherLogin)?.deviceId, another.deviceId)
        let otherPort = try AccountLogin(server: "https://backup.example.com:8443", username: "another", password: "password")
        XCTAssertNil(state.rememberedDevice(for: otherPort))
        let otherScheme = try AccountLogin(server: "http://backup.example.com:443", username: "first", password: "password")
        XCTAssertNil(state.rememberedDevice(for: otherScheme))

        state.signIn(AccountSession(device: first, bearerToken: "refreshed-token"))
        XCTAssertEqual(state.profile, first.profile)
        XCTAssertEqual(state.devices.count, 2)
    }

    func testExplicitHTTPOriginSupportsVPNAddressesAndDefaultPort() throws {
        let ipv4 = try AccountLogin.serverURL("http://10.10.0.2:8080")
        let ipv6 = try AccountLogin.serverURL("http://[fd00::2]:8080")
        XCTAssertEqual(ipv4.scheme, "http")
        XCTAssertEqual(ipv6.port, 8080)
        XCTAssertEqual(try SecureSession.resolve("/v1/timeline?limit=1", base: ipv4).absoluteString,
            "http://10.10.0.2:8080/v1/timeline?limit=1")
        let base = try AccountLogin.serverURL("http://backup.example.com")
        XCTAssertTrue(AccountLogin.sameOrigin(base, try AccountLogin.serverURL("http://BACKUP.example.com:80")))
        XCTAssertFalse(AccountLogin.sameOrigin(base, try AccountLogin.serverURL("http://backup.example.com:443")))
    }

    func testResourceURLRejectsSchemeHostPortAndUserInfoChanges() throws {
        let base = try AccountLogin.serverURL("http://backup.example.com:8080")
        let path = "/v1/resources/fixture/content"
        XCTAssertEqual(try SecureSession.resolve(path, base: base).path, path)
        for origin in ["https://backup.example.com:8080", "http://another.example.com:8080",
                       "http://backup.example.com:80", "http://user@backup.example.com:8080"] {
            XCTAssertThrowsError(try SecureSession.resolve(origin + path, base: base), origin)
        }
        let https = try AccountLogin.serverURL("https://backup.example.com:8080")
        XCTAssertThrowsError(try SecureSession.resolve("http://backup.example.com:8080" + path, base: https))
    }

    @MainActor
    func testBackupPreferencesTakeEffectImmediatelyAndStayWithTheirAccount() {
        let first = AccountDevice(server: "https://backup.example.com", username: "first", accountId: UUID(), deviceId: UUID())
        let second = AccountDevice(server: "https://backup.example.com", username: "second", accountId: UUID(), deviceId: UUID())
        let preferences = MobileContractV1.preferences
        defer {
            for device in [first, second] {
                preferences.removeObject(forKey: "account-backup-settings-v1.\(device.profile)")
            }
        }
        var state = AccountState()
        state.signIn(AccountSession(device: first, bearerToken: "first-token"))
        let coordinator = BackupCoordinator(accounts: state)
        coordinator.setAlbum("first-album", enabled: true)
        var edited = coordinator.backupPreferences
        edited.wifiOnly = false
        edited.chargingOnly = true
        edited.backupPhotos = false
        edited.backupVideos = false
        coordinator.updateBackupPreferences(edited)
        let restored = BackupCoordinator(accounts: state)
        XCTAssertEqual(restored.backupPreferences, edited)
        XCTAssertEqual(coordinator.status, "备份偏好已生效")

        state.signIn(AccountSession(device: second, bearerToken: "second-token"))
        coordinator.applyAccountState(state)
        XCTAssertEqual(coordinator.backupPreferences, BackupPreferences())
        state.signIn(AccountSession(device: first, bearerToken: "refreshed-token"))
        coordinator.applyAccountState(state)
        XCTAssertEqual(coordinator.backupPreferences, edited)
    }

    func testRejectsInvalidOriginAndMissingCredentials() {
        for address in ["backup.example.com", "ftp://backup.example.com", "https://user:secret@backup.example.com",
                        "http://backup.example.com/admin/", "https://backup.example.com/?token=x", "http://backup.example.com/#fragment",
                        "http://backup.example.com:0", "http://backup.example.com:65536", "http:///"] {
            XCTAssertThrowsError(try AccountLogin(server: address, username: "user", password: "password"), address)
        }
        XCTAssertThrowsError(try AccountLogin(server: "https://backup.example.com", username: " ", password: "password"))
        XCTAssertThrowsError(try AccountLogin(server: "https://backup.example.com", username: "user", password: ""))
    }

    func testEmptyTokenCannotReportSuccessfulLogin() async throws {
        let login = try AccountLogin(server: "https://backup.example.com", username: "user", password: "password")
        do {
            _ = try await login.authenticate(previousDevice: nil, prepareSession: {}) { _, _, _, _ in
                LoginResponse(bearerToken: "", accountId: UUID(), deviceId: UUID())
            }
            XCTFail("Missing bearer token must not produce a session")
        } catch { XCTAssertTrue(error.localizedDescription.contains("有效登录凭据")) }
    }
}
