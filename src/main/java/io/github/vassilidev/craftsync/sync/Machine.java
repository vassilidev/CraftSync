package io.github.vassilidev.craftsync.sync;

import static io.github.vassilidev.craftsync.CraftSync.LOG;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** This computer as the others see it: a random id to tell "open elsewhere", and its name for the player. */
final class Machine {
	private final Path home;
	private @Nullable String id;
	private @Nullable String host;

	Machine(Path home) {
		this.home = home;
	}

	/**
	 * Renewed when the game folder was copied from another machine, so two computers never share an id. Replacing every
	 * network card renews it too, on purpose: at worst a world this computer left open asks once whether it's open
	 * elsewhere, a safer mistake than two computers sharing an id.
	 */
	synchronized String id() {
		if (id == null) {
			Path file = home.resolve("pc-id");
			Set<String> macs = macAddresses();
			try {
				List<String> lines = Files.exists(file) ? Files.readAllLines(file) : List.of();
				Set<String> known = lines.size() > 1 ? Set.of(lines.get(1).split(",")) : Set.of();
				boolean sameMachine = lines.size() > 1 && (macs.isEmpty() ? lines.get(1).isEmpty() : macs.stream().anyMatch(known::contains));
				if (!sameMachine) {
					Files.createDirectories(home);
					lines = List.of(UUID.randomUUID().toString(), String.join(",", macs));
					Files.write(file, lines);
				}
				id = lines.get(0).trim();
			} catch (IOException e) {
				id = UUID.randomUUID().toString();
			}
		}
		return id;
	}

	synchronized String host() {
		if (host == null) {
			String env = System.getenv("COMPUTERNAME");
			try {
				host = env != null ? env : InetAddress.getLocalHost().getHostName().replaceFirst("\\.local$", "");
			} catch (IOException e) {
				host = "PC";
			}
		}
		return host;
	}

	private static Set<String> macAddresses() {
		Set<String> macs = new TreeSet<>();
		try {
			for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
				byte[] mac = nic.getHardwareAddress();
				// Locally administered addresses are random (privacy, VMs): only factory ones identify the machine.
				if (mac != null && mac.length == 6 && (mac[0] & 0x02) == 0) {
					macs.add(HexFormat.of().formatHex(mac));
				}
			}
		} catch (IOException e) {
			LOG.warn("Could not list network interfaces", e);
		}
		return macs;
	}
}
