package com.godot.game;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** Page-local results. OkHttp parses each page off the UI thread; only the main thread owns the lists. */
final class GitHubContributors {
	private static final class Http {
		static final OkHttpClient CLIENT = new OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build();
	}

	private record Contributor(long id, String login) {}

	private final Handler main = new Handler(Looper.getMainLooper());
	private final Call.Factory transport;
	private final Repository[] repositories = {
		new Repository(ExtraSettingsUpdateChecker.REPOSITORY),
		new Repository(CompatPackReleaseTrust.REPOSITORY)
	};

	GitHubContributors() {
		this(request -> Http.CLIENT.newCall(request));
	}

	GitHubContributors(Call.Factory transport) {
		this.transport = transport;
	}

	void load(Runnable onChange) {
		if (isLoading() || isComplete()) return;
		for (Repository repo : repositories) {
			if (!repo.complete) repo.request(onChange);
		}
		onChange.run();
	}

	void cancel() {
		for (Repository repo : repositories) repo.cancel();
	}

	boolean isLoading() {
		for (Repository repo : repositories) if (repo.pending != null) return true;
		return false;
	}

	boolean isComplete() {
		for (Repository repo : repositories) if (!repo.complete) return false;
		return true;
	}

	List<String> logins() {
		List<String> names = new ArrayList<>();
		Set<Long> ids = new HashSet<>();
		Set<String> logins = new HashSet<>();
		// Preserve GitHub order, launcher first, regardless of which request finished first.
		for (Repository repo : repositories) {
			for (Contributor user : repo.users) {
				if (user.id > 0 && !ids.add(user.id)) continue;
				if (logins.add(user.login.toLowerCase(Locale.ROOT))) names.add(user.login);
			}
		}
		return names;
	}

	private final class Repository {
		final String name;
		final List<Contributor> users = new ArrayList<>();
		int page = 1;
		Call pending;
		boolean complete;

		Repository(String name) { this.name = name; }

		void cancel() {
			if (pending != null) pending.cancel();
			pending = null;
		}

		void request(Runnable onChange) {
			Request request = new Request.Builder()
				.url("https://api.github.com/repos/" + name + "/contributors?per_page=100&page=" + page)
				.header("User-Agent", ExtraSettingsUpdateChecker.USER_AGENT)
				.header("Accept", "application/vnd.github+json")
				.header("X-GitHub-Api-Version", "2022-11-28")
				.build();
			pending = transport.newCall(request);
			pending.enqueue(new Callback() {
				@Override public void onFailure(Call call, IOException error) {
					main.post(() -> finish(call, null, false, onChange));
				}

				@Override public void onResponse(Call call, Response response) {
					try (response) {
						if (response.isSuccessful()) {
							List<Contributor> batch = response.code() == 204 ? Collections.emptyList() : parse(response.body().string());
							boolean more = response.header("Link", "").contains("rel=\"next\"");
							main.post(() -> finish(call, batch, more, onChange));
							return;
						}
					} catch (IOException | JSONException e) {
						// Keep earlier pages available and retry only the failed page.
					}
					main.post(() -> finish(call, null, false, onChange));
				}
			});
		}

		private void finish(Call call, List<Contributor> batch, boolean more, Runnable onChange) {
			if (pending != call) return;
			pending = null;
			if (batch != null) {
				users.addAll(batch);
				page++;
				complete = !more;
				if (more) {
					request(onChange);
					return;
				}
			}
			onChange.run();
		}
	}

	private static List<Contributor> parse(String json) throws JSONException {
		JSONArray entries = new JSONArray(json);
		List<Contributor> users = new ArrayList<>();
		for (int i = 0; i < entries.length(); i++) {
			JSONObject entry = entries.optJSONObject(i);
			if (entry == null || !(entry.opt("login") instanceof String login)) continue;
			login = login.trim();
			if (login.isEmpty() || "Bot".equalsIgnoreCase(entry.optString("type"))
					|| login.toLowerCase(Locale.ROOT).endsWith("[bot]")) continue;
			users.add(new Contributor(entry.optLong("id"), login));
		}
		return users;
	}
}
