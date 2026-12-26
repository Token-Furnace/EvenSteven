# DEMO script -- runs ONLY with --demo-fake (offline scripted door, no phone, answers scripted)
act action.tap op=tap ref=dialpad_sip_audio_button
expect line.status==connected within 5
assert call.state==active for 2
act action.tap op=tap ref=incall_hangup_button
note call finished cleanly
expect line.status==connected within 5
