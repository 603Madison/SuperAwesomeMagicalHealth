# SuperAwesomeMagicalHealth: privacy

SuperAwesomeMagicalHealth is a personal health app that people run on their own server. It is
open-source software, not a company or a service: there is no SuperAwesomeMagicalHealth company,
and nobody behind the software receives, stores or sees anyone's data.

## What it reads

Only what you connect, and only to show it to you:

- **From your patient portal** (Epic MyChart, athenahealth): your lab results, vital signs,
  medications, conditions, allergies, immunizations and procedures.
- **From your health insurer** (Anthem): your claims (medical, pharmacy, dental and vision), what
  was billed, what your plan paid, what you owe and why anything was denied, and your plan.

You sign in on your portal's or insurer's own page and allow access there. The app never sees
your password there, and it never writes or changes anything.

## Where it's kept

On your server alone: the one you, or someone you trust, runs. It is kept there encrypted. The
access your portal or insurer gives is kept encrypted too, and never leaves the server.

The server asks your portal or insurer for your information when you connect, and about once a day
after. Nothing of yours is sent to them. The app lists every place your data could go in
Settings › Where your data goes, and each one can be paused there.

## Never sold or shared

- It's never sold, and never used for advertising or research.
- It's never sent to any other company or service, including tech companies and AI providers.
- It's never offered to AI assistants or connector links, and never shared with other people on
  the server, even through a share.
- The server's admins can't open it in the app. Whoever runs the computer it's on could, as with
  any server.

## Delete it any time

Disconnect in the app (You › Medical records) and choose whether to delete everything it brought
in or keep it. Deleting your account deletes all of it. You can also remove the app's access in
your portal's or insurer's own settings.

## Changes

This may be updated in this repository. The current version is always here. The terms of use are
in [TERMS.md](TERMS.md).
