package com.voxymap.mixin;

import com.voxymap.XaeroWorldWaypoints;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Optional Xaero hook (separate, non-required mixin config). Injects built-in Voxy Map waypoints
 * into Xaero's world-provider collection right before Xaero filters/sorts it for in-world drawing.
 * No Xaero types are referenced at compile time, so Xaero stays an optional runtime dependency.
 */
@Mixin(targets = "xaero.hud.minimap.waypoint.render.AbstractWaypointRenderProvider", remap = false)
public abstract class XaeroWorldWaypointMixin {
    @Shadow(remap = false)
    private List<Object> collectingList;

    @Inject(method = "begin",
            at = @At(value = "INVOKE", target = "Ljava/util/List;stream()Ljava/util/stream/Stream;", shift = At.Shift.BEFORE, remap = false),
            remap = false)
    private void voxymap$appendBuiltinWorldWaypoints(CallbackInfo ci) {
        XaeroWorldWaypoints.appendForProvider(this, collectingList);
    }
}
