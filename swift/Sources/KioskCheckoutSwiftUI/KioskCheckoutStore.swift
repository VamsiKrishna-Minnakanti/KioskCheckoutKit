#if canImport(Observation)
import Observation
import KioskCheckoutCore

/// Thin SwiftUI/Observation state holder bridging the actor-isolated KioskCheckoutEngine to the MainActor.
/// Uses monotonic sequence numbers to prevent out-of-order MainActor resumes from regressing state.
@MainActor
@Observable
public final class KioskCheckoutStore {
    public private(set) var state: KioskState = .idle
    public private(set) var lastEffects: [KioskEffect] = []

    private let engine: KioskCheckoutEngine
    private var lastAppliedSequence: UInt64 = 0

    public init(engine: KioskCheckoutEngine = KioskCheckoutEngine()) {
        self.engine = engine
    }

    public func syncInitialState() async {
        let current = await engine.currentState
        if lastAppliedSequence == 0 {
            self.state = current
        }
    }

    public func send(_ event: KioskEvent) async {
        let transition = await engine.send(event)
        apply(transition)
    }

    /// Streams all engine transitions (including external scanner/terminal events) in order.
    public func observeTransitions() async {
        await syncInitialState()
        for await transition in await engine.transitions() {
            apply(transition)
        }
    }

    private func apply(_ transition: KioskTransition) {
        guard transition.sequence >= lastAppliedSequence else { return }
        lastAppliedSequence = transition.sequence
        self.state = transition.state
        self.lastEffects = transition.effects
    }
}
#endif
