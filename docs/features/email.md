---
layout: default
title: Email & Mail Rules
---

# Email & Mail Rules

Read, compose, and automate email over standard IMAP and SMTP without leaving Haven.

## Mail accounts and attachments

Add one or more **Email** profiles on the **Connections** tab for any mailbox supporting standard IMAP + SMTP username and password authentication (including Fastmail, self-hosted Dovecot/Postfix servers, Gmail, iCloud, Yahoo, and Outlook accounts configured with an app-specific password). OAuth-only corporate or Workspace tenants without IMAP password support are not supported.

- **Multi-account view:** Switch between saved mailboxes from the account picker, browse folders, search messages, and compose, reply, or forward.
- **Cross-filesystem attachments:** Save incoming attachments straight to any open Haven storage backend (local folders, Android SAF picker, SFTP, SMB, or rclone cloud remotes), or attach outgoing files directly from any of them.

## Mail Rules (inbound automation)

Open the overflow menu on the Mail screen to manage **Mail Rules** that evaluate newly arrived messages:

- **Conditions:** Match `ALL` or `ANY` rules across `From`, `To`, `Subject`, `Body`, arbitrary headers, unread status, or attachment presence using substring, exact, glob, or regular-expression patterns.
- **Actions:** Mark read/unread, flag/unflag, move to folder, delete, or post an Android notification. Paired [MCP agents](../mcp-tools.md) can also author advanced rules (`create_mail_rule`) that save attachments, execute a server command, or trigger an MCP tool; the in-app editor displays agent-authored advanced rules read-only so manual edits cannot corrupt them.
- **Master switch & background approval queue:** Mail Rules stay inactive until you turn on the master automation toggle, record a firing log of matched messages, and hold destructive actions matched while Haven is in the background inside a **pending-approval queue** so you can explicitly approve or reject them.

---

[← All features](../FEATURES.md)
