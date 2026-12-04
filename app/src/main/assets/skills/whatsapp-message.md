---
name: Send WhatsApp Message
description: Send a WhatsApp message end-to-end — direct zara_whatsapp_send auto-tap first, Accessibility UI Send fallback second
whenToUse: when the user asks to WhatsApp, message, or text someone on WhatsApp
---
1. DIRECT AUTO-SEND (preferred): Call `zara_whatsapp_send(recipient, message)` directly.
   - It resolves contacts cleanly, opens the verified chat, taps Send via Accessibility, and confirms delivery automatically.
   - If the user dictated what to send ("send X to Amma on WhatsApp"), call `zara_whatsapp_send` directly — do NOT open a pre-filled draft and tell the user to tap Send.
   - If YOU suggested/composed a reply ("what should I reply?"), call `propose_action(app="WhatsApp", to=<recipient>, message=<reply>, suggested_by_ai=true)` first so the user gets the `Send / Edit / Cancel` card, and immediately call `zara_whatsapp_send` once approved.

2. VERIFICATION & FALLBACK: If `zara_whatsapp_send` returns `status=PREFILLED` because the Send button needed a UI retry (and Accessibility is active), call `read_screen` and tap the Send button directly yourself instead of leaving it pre-filled for the user. If Accessibility is disabled or multiple contacts matched, handle disambiguation cleanly.

3. UI FALLBACK (only when no phone number is found in contacts):
   Open WhatsApp, search the contact/group name, tap the matching chat result, type the message, and tap Send.

4. Sending to the WRONG person is the worst failure mode here. If the chat title shown on screen does not match the person the user named, stop and ask_user before sending.
