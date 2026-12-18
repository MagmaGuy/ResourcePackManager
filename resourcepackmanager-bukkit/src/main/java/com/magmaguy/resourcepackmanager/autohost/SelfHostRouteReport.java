package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier;

/**
 * What the latest check of one self-hosted route found, kept for
 * {@code /rspm status}.
 *
 * @param label           short name of the route ("same port", "self-host port 25566", ...)
 * @param url             the URL players would be sent
 * @param internalFailure why this server could not download the pack from itself, or null when it could
 * @param outside         the outside check, or null when the internal check already failed
 * @param ownFetchFailure why this server could not download the pack through the public URL, or null
 *                        when it could or the download was not attempted
 * @param accepted        whether the route passed and may be sent to players
 * @param provenFromHere  whether the outside check could not run but this server did download the
 *                        pack through the public URL; enough only when remote hosting is unavailable
 * @param note            one sentence for the admin
 * @param fromProxy       whether the route's host came from the proxy's server list rather than from this
 *                        server's own detection or config. Such a host may resolve privately or work only
 *                        through NAT loopback, so only the outside check can confirm it.
 */
public record SelfHostRouteReport(String label, String url, String internalFailure, RouteVerifier.Result outside,
                                  String ownFetchFailure, boolean accepted, boolean provenFromHere, String note,
                                  boolean fromProxy) {

    public SelfHostRouteReport(String label, String url, String internalFailure, RouteVerifier.Result outside,
                               String ownFetchFailure, boolean accepted, boolean provenFromHere, String note) {
        this(label, url, internalFailure, outside, ownFetchFailure, accepted, provenFromHere, note, false);
    }

    /** This report with its host marked as coming, or not, from the proxy. */
    public SelfHostRouteReport withFromProxy(boolean fromProxy) {
        return fromProxy == this.fromProxy ? this : new SelfHostRouteReport(label, url, internalFailure, outside,
                ownFetchFailure, accepted, provenFromHere, note, fromProxy);
    }

    /** True when the outside check found the port closed, filtered or not carrying HTTP. */
    public boolean blocked() {
        return outside != null && outside.outcome() == RouteVerifier.Outcome.BLOCKED;
    }
}
