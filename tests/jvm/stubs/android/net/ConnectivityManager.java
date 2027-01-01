package android.net;

/** Test-only stub: reports one VPN network iff vpnActive. */
public class ConnectivityManager {
    public boolean vpnActive;
    public Network[] getAllNetworks() {
        return vpnActive ? new Network[] { new Network() } : new Network[0];
    }
    public NetworkCapabilities getNetworkCapabilities(Network network) {
        return new NetworkCapabilities(vpnActive);
    }
}
