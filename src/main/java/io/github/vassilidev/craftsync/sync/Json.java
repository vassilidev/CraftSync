package io.github.vassilidev.craftsync.sync;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

final class Json {
	static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	private Json() {}
}
