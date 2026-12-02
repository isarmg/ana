import XCTest
@testable import Ana

final class LocalGalleryLoadStateTests: XCTestCase {
    func testRefreshRequestsCoalesceAndKeepTheStrongestScanRequest() throws {
        var state = LocalGalleryLoadState()
        XCTAssertNil(state.request(.read, profile: "account"))
        state.appear(profile: "account")
        let initial = try XCTUnwrap(state.request(.read, profile: "account"))
        XCTAssertTrue(state.isBusy)

        XCTAssertNil(state.request(.read, profile: "account"))
        XCTAssertNil(state.request(.scan, profile: "account"))
        XCTAssertNil(state.request(.read, profile: "account"))
        XCTAssertEqual(state.finish(initial, profile: "account"), .refresh(.scan))
        XCTAssertFalse(state.isBusy)

        let refresh = try XCTUnwrap(state.request(.scan, profile: "account"))
        XCTAssertEqual(state.finish(refresh, profile: "account"), .finished)
    }

    func testLateCompletionCannotFinishOrDrainTheCurrentAppearance() throws {
        var state = LocalGalleryLoadState()
        state.appear(profile: "account")
        let retired = try XCTUnwrap(state.begin(profile: "account"))
        XCTAssertNil(state.request(.scan, profile: "account"))
        state.disappear()
        XCTAssertFalse(state.isBusy)
        XCTAssertFalse(state.isCurrent(retired, profile: "account"))
        XCTAssertNil(state.finish(retired, profile: "account"))

        state.appear(profile: "account")
        let current = try XCTUnwrap(state.request(.read, profile: "account"))
        XCTAssertNil(state.request(.read, profile: "account"))
        XCTAssertNil(state.finish(retired, profile: "account"))
        XCTAssertFalse(state.isCurrent(current, profile: "other-account"))
        XCTAssertNil(state.finish(current, profile: "other-account"))
        XCTAssertTrue(state.isBusy)
        XCTAssertEqual(state.finish(current, profile: "account"), .refresh(.read))
    }

    func testProfileChangeWhileVisibleRetiresOldWorkAndAllowsANewLoad() throws {
        var state = LocalGalleryLoadState()
        state.appear(profile: "first")
        let first = try XCTUnwrap(state.request(.read, profile: "first"))
        XCTAssertNil(state.request(.scan, profile: "first"))

        XCTAssertTrue(state.appear(profile: "second"))
        let second = try XCTUnwrap(state.request(.read, profile: "second"))
        XCTAssertNil(state.finish(first, profile: "first"))
        XCTAssertTrue(state.isBusy)
        XCTAssertEqual(state.finish(second, profile: "second"), .finished)
    }

    @MainActor func testReadPlanPaintsNewAuthorizedQueriesAndReusesUnchangedCache() async {
        let unchanged = await execution(fullAccess: true, showingQuery: false, result: .unchanged)
        XCTAssertEqual(unchanged, ["read", "reconcile"])
        let changed = await execution(fullAccess: true, showingQuery: false, result: .changed)
        XCTAssertEqual(changed, ["read", "reconcile", "read"])
    }

    @MainActor func testReadPlanKeepsDisplayedFullAccessAndClearsLimitedAccess() async {
        for change in [LocalGalleryReadPlan.Reconciliation.unchanged, .changed] {
            let displayed = await execution(fullAccess: true, showingQuery: true, result: change)
            XCTAssertEqual(displayed, ["reconcile", "read"])
        }
        for showingQuery in [false, true] {
            let limited = await execution(fullAccess: false, showingQuery: showingQuery, result: .changed)
            XCTAssertEqual(limited, ["clear", "reconcile", "read"])
        }
    }

    @MainActor func testRetiredReadPlanCannotPublishAfterReconciliation() async {
        let fullAccess = await execution(fullAccess: true, showingQuery: true, result: .retired)
        XCTAssertEqual(fullAccess, ["reconcile"])
        let limited = await execution(fullAccess: false, showingQuery: true, result: .retired)
        XCTAssertEqual(limited, ["clear", "reconcile"])
    }

    @MainActor private func execution(fullAccess: Bool, showingQuery: Bool,
        result: LocalGalleryReadPlan.Reconciliation) async -> [String] {
        var operations: [String] = []
        let plan = LocalGalleryReadPlan(hasFullAccess: fullAccess, isDisplayingQuery: showingQuery)
        await plan.run(read: { operations.append("read") }, clear: { operations.append("clear") }) {
            operations.append("reconcile")
            return result
        }
        return operations
    }
}
