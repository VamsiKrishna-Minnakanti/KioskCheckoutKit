#if canImport(SwiftUI) && canImport(Observation)
import Observation
import SwiftUI
import KioskCheckoutCore

/// Thin SwiftUI state holder bridging the actor-isolated KioskCheckoutEngine to the MainActor.
@MainActor
@Observable
public final class KioskCheckoutStore {
    public private(set) var state: KioskState = .idle
    public private(set) var lastEffects: [KioskEffect] = []

    private let engine: KioskCheckoutEngine

    public init(engine: KioskCheckoutEngine = KioskCheckoutEngine()) {
        self.engine = engine
    }

    public func send(_ event: KioskEvent) async {
        let transition = await engine.send(event)
        self.state = transition.state
        self.lastEffects = transition.effects
    }
}
#endif
