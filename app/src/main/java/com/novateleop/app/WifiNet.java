package com.novateleop.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import com.novateleop.discovery.DiscoveryScanner;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

/**
 * The headset's own IPv4 address on the local network (interface address and prefix only; the
 * SSID is deliberately not read, it would need the location permission).
 */
final class WifiNet implements DiscoveryScanner.SocketHook {
    final String address;
    final int prefixLength;
    final String interfaceName;
    private final Network network;      // null when found through java.net only

    private WifiNet(String address, int prefixLength, String interfaceName, Network network) {
        this.address = address;
        this.prefixLength = prefixLength;
        this.interfaceName = interfaceName;
        this.network = network;
    }

    /** The Wi-Fi network's IPv4 address; failing that, any other non-loopback IPv4 interface
     *  that is up; null if the headset has no local network. */
    static WifiNet find(Context context) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null) {
            try {
                for (Network n : cm.getAllNetworks()) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                    LinkProperties lp = cm.getLinkProperties(n);
                    if (caps == null || lp == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
                    for (LinkAddress la : lp.getLinkAddresses()) {
                        if (la.getAddress() instanceof Inet4Address) {
                            return new WifiNet(la.getAddress().getHostAddress(), la.getPrefixLength(),
                                    lp.getInterfaceName(), n);
                        }
                    }
                }
            } catch (RuntimeException e) {
                // fall through to the interface list
            }
        }
        try {
            Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            while (all != null && all.hasMoreElements()) {
                NetworkInterface nif = all.nextElement();
                if (!nif.isUp() || nif.isLoopback() || nif.isPointToPoint()) continue;
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (a instanceof Inet4Address && !a.isLinkLocalAddress()) {
                        return new WifiNet(a.getHostAddress(), ia.getNetworkPrefixLength(), nif.getName(), null);
                    }
                }
            }
        } catch (IOException e) {
            // no interface information
        } catch (RuntimeException e) {
            // no interface information
        }
        return null;
    }

    /** Pins a discovery socket to the Wi-Fi network (best effort; it is already bound to the
     *  interface address). */
    @Override
    public void configure(DatagramSocket socket) {
        if (network == null) return;
        try {
            network.bindSocket(socket);
        } catch (IOException e) {
            // keep the address binding only
        } catch (RuntimeException e) {
            // keep the address binding only
        }
    }
}
