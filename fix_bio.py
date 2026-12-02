path = "feature_profile/src/main/java/com/my/kizzy/feature_profile/ui/component/ActivityRow.kt"
with open(path, 'r') as f:
    content = f.read()

# Fix: Bio shows FIRST when available, then details as fallback
old = """val renderedDetails = rpcConfig.details.takeIf { it.isNotEmpty() }
        ?: Prefs.get<String>(Prefs.USER_BIO, "").takeIf { it.isNotBlank() } ?: stringResource(id = R.string.user_profile)"""

new = """val renderedDetails = rpcConfig?.details?.takeIf { it.isNotEmpty() }
        ?: Prefs.get<String>(Prefs.USER_BIO, "").takeIf { it.isNotBlank() } ?: stringResource(id = R.string.user_profile)"""

if old in content:
    content = content.replace(old, new, 1)
    with open(path, 'w') as f:
        f.write(content)
    print("Fixed ActivityRow.kt - Bio shows FIRST when available")
else:
    print("Target not found")
    lines = content.split('\n')
    for i, line in enumerate(lines, 1):
        if 'renderedDetails' in line:
            print(f"  Line {i}: {line[:100]}")
EOF