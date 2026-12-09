import 'dart:convert';
import 'dart:io' show SameSite;

import 'package:cookie_jar/cookie_jar.dart';

import 'domains.dart';

/// 外部文件只能描述 Cookie，不能携带任意文件路径或扩大站点权限。
void validateCookieSnapshot(Object? snapshot, {List<String>? domains}) {
  Never invalid() => throw const FormatException('备份数据无效');
  if (snapshot is! Map) invalid();
  bool hostAllowed(Object? value) =>
      value is String &&
      publicDomainHost(value.replaceFirst(RegExp(r'^\.'), '')) &&
      (domains == null ||
          hostInDomains(value.replaceFirst(RegExp(r'^\.'), ''), domains));

  void paths(Object? data, String host, {required bool shared}) {
    if (data is! Map) invalid();
    for (final path in data.entries) {
      if (path.key is! String ||
          !(path.key as String).startsWith('/') ||
          path.value is! Map) {
        invalid();
      }
      for (final entry in (path.value as Map).entries) {
        if (entry.key is! String || entry.value is! String) invalid();
        try {
          final stored = SerializableCookie.fromJson(entry.value as String);
          final cookie = stored.cookie;
          final domain = cookie.domain?.replaceFirst(RegExp(r'^\.'), '');
          if (stored.createTimeStamp < 0 ||
              cookie.name != entry.key ||
              (cookie.path ?? '/') != path.key ||
              (shared
                  ? domain != host.replaceFirst(RegExp(r'^\.'), '')
                  : domain != null)) {
            invalid();
          }
        } catch (_) {
          invalid();
        }
      }
    }
  }

  for (final entry in snapshot.entries) {
    if (entry.key is! String || entry.value is! String) invalid();
    // FileStorage 的固定目录；统一分隔符以便跨平台恢复。
    final segments = (entry.key as String).split('/');
    if (segments.length != 2 || segments.first != 'ie0_ps1') invalid();
    final name = segments.last;
    Object? data;
    try {
      data = jsonDecode(entry.value as String);
    } catch (_) {
      invalid();
    }
    if (name == '.index') {
      if (data is! List || data.any((host) => !hostAllowed(host))) invalid();
      // cookie_jar 会在主机文件被删除后仍把主机名留在 .index 中（cookie 全部
      // 过期，或全部为共享域 cookie 而收进 .domains）。缺少主机文件只表示该
      // 主机没有站点本地 Cookie，不影响快照安全性。
    } else if (name == '.domains') {
      if (data is! Map) invalid();
      for (final domain in data.entries) {
        if (!hostAllowed(domain.key)) invalid();
        paths(domain.value, domain.key as String, shared: true);
      }
    } else {
      if (!hostAllowed(name)) invalid();
      paths(data, name, shared: false);
    }
  }
}

/// Older Windows backups store records instead of cookie_jar file snapshots.
Map<String, String> normalizeCookieSnapshot(Object? input) {
  if (input is Map) {
    validateCookieSnapshot(input);
    return input.cast<String, String>();
  }
  if (input is! List) throw const FormatException('备份数据无效');
  final hosts = <String, Map<String, Map<String, String>>>{};
  final domains = <String, Map<String, Map<String, String>>>{};
  for (final raw in input) {
    if (raw is! Map) throw const FormatException('备份数据无效');
    final domain = raw['Domain'],
        path = raw['Path'],
        expiry = raw['ExpiresAtMs'];
    if (domain is! String ||
        path is! String ||
        raw['Name'] is! String ||
        raw['Value'] is! String ||
        expiry != null && expiry is! int) {
      throw const FormatException('备份数据无效');
    }
    if (expiry is int && expiry <= DateTime.now().millisecondsSinceEpoch) {
      continue;
    }
    final host = domain.replaceFirst(RegExp(r'^\.'), '').toLowerCase();
    final shared = raw['HostOnly'] is bool
        ? raw['HostOnly'] == false
        : domain.startsWith('.');
    final cookie = Cookie(raw['Name'], raw['Value'])
      ..path = path
      ..domain = shared ? host : null
      ..secure = raw['Secure'] as bool
      ..httpOnly = raw['HttpOnly'] as bool;
    if (raw['SameSite'] is String) {
      cookie.sameSite = SameSite.values
          .where(
            (s) =>
                s.name.toLowerCase() ==
                raw['SameSite'].toString().toLowerCase(),
          )
          .firstOrNull;
    }
    if (expiry is int) {
      cookie.expires = DateTime.fromMillisecondsSinceEpoch(expiry, isUtc: true);
    }
    final entries = (shared ? domains : hosts)
        .putIfAbsent(host, () => {})
        .putIfAbsent(path, () => {});
    entries[cookie.name] = SerializableCookie(cookie).toJson();
  }
  final snapshot = {
    for (final entry in hosts.entries)
      'ie0_ps1/${entry.key}': jsonEncode(entry.value),
    'ie0_ps1/.index': jsonEncode(hosts.keys.toList()),
    'ie0_ps1/.domains': jsonEncode(domains),
  };
  validateCookieSnapshot(snapshot);
  return snapshot;
}

/// 备份里可能包含插件未声明的辅助主机（CDN、镜像、跳转域）。恢复时按插件
/// 声明域裁剪快照，而不是让整份备份失效；越界条目直接丢弃。
Map<String, String> scopeCookieSnapshot(
  Map<String, String> snapshot,
  List<String> domains,
) {
  bool allowed(String host) {
    final normalized = host.replaceFirst(RegExp(r'^\.'), '');
    return publicDomainHost(normalized) && hostInDomains(normalized, domains);
  }

  final result = <String, String>{};
  final hosts = <String>[];
  String? sharedDomains;
  for (final entry in snapshot.entries) {
    final segments = entry.key.split('/');
    if (segments.length != 2 || segments.first != 'ie0_ps1') continue;
    final name = segments.last;
    if (name == '.index') continue;
    if (name == '.domains') {
      sharedDomains = entry.value;
      continue;
    }
    if (!allowed(name)) continue;
    result[entry.key] = entry.value;
    hosts.add(name);
  }
  if (sharedDomains != null) {
    try {
      final data = jsonDecode(sharedDomains);
      if (data is Map) {
        final kept = <String, Object?>{};
        for (final domain in data.entries) {
          final key = domain.key;
          if (key is String && allowed(key)) kept[key] = domain.value;
        }
        if (kept.isNotEmpty) result['ie0_ps1/.domains'] = jsonEncode(kept);
      }
    } catch (_) {
      // 无法解析的共享域数据直接丢弃。
    }
  }
  result['ie0_ps1/.index'] = jsonEncode(hosts);
  return result;
}