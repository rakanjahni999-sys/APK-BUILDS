package com.pslive.tv

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {

    fun getLocalIpv4Addresses(): List<String> {
        val preferred = mutableListOf<String>()
        val fallback = mutableListOf<String>()

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback || intf.isVirtual) continue
                val name = intf.name.lowercase()
                val addrs = intf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("127.")) continue
                        if (name.startsWith("wlan") || name.startsWith("eth")) {
                            preferred.add(ip)
                        } else {
                            fallback.add(ip)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        return (preferred + fallback).distinct()
    }
}
