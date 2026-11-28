import 'package:flutter/material.dart';

/// SatGuard's reusable visual system.
///
/// Keep presentation components here. Feature modules should compose these
/// widgets rather than introducing their own colours, card styles or buttons.

abstract final class SatColors {
  static const space = Color(0xFF04070D);
  static const navy = Color(0xFF0A1630);
  static const navyLight = Color(0xFF10264A);
  static const panel = Color(0xE610203B);
  static const panelRaised = Color(0xFF122747);
  static const panelBorder = Color(0xFF24436F);

  static const blue = Color(0xFF2F6FDB);
  static const blueBright = Color(0xFF65B7FF);
  static const cyan = Color(0xFF52D7F2);
  static const blueDeep = Color(0xFF16408F);

  static const silver = Color(0xFFE8EDF5);
  static const silverDim = Color(0xFFAAB6C8);
  static const textMuted = Color(0xFF7889A3);

  static const red = Color(0xFFE13B50);
  static const redDeep = Color(0xFF8E1020);
  static const amber = Color(0xFFFFB547);
  static const green = Color(0xFF42C99A);
}

abstract final class SatRadii {
  static const panel = 18.0;
  static const control = 12.0;
  static const pill = 999.0;
}

abstract final class SatSpacing {
  static const xs = 4.0;
  static const sm = 8.0;
  static const md = 12.0;
  static const lg = 16.0;
  static const xl = 20.0;
  static const xxl = 24.0;
}

abstract final class SatText {
  static const eyebrow = TextStyle(
    color: SatColors.silverDim,
    fontSize: 10,
    fontWeight: FontWeight.w800,
    letterSpacing: 2.0,
  );

  static const label = TextStyle(
    color: SatColors.silverDim,
    fontSize: 11,
    fontWeight: FontWeight.w700,
    letterSpacing: 1.1,
  );

  static const body = TextStyle(
    color: SatColors.silver,
    fontSize: 14,
    height: 1.4,
  );

  static const muted = TextStyle(
    color: SatColors.textMuted,
    fontSize: 12,
    height: 1.4,
  );

  static const title = TextStyle(
    color: SatColors.silver,
    fontSize: 16,
    fontWeight: FontWeight.w700,
    letterSpacing: 0.2,
  );

  static const metric = TextStyle(
    color: SatColors.silver,
    fontSize: 26,
    fontWeight: FontWeight.w800,
    letterSpacing: -0.5,
    height: 1.1,
  );
}

ThemeData buildSatTheme() {
  final base = ThemeData(
    brightness: Brightness.dark,
    useMaterial3: true,
  );

  final scheme = const ColorScheme.dark(
    primary: SatColors.blueBright,
    onPrimary: Colors.white,
    secondary: SatColors.cyan,
    onSecondary: SatColors.space,
    error: SatColors.red,
    onError: Colors.white,
    surface: SatColors.navy,
    onSurface: SatColors.silver,
    surfaceContainerHighest: SatColors.panelRaised,
    outline: SatColors.panelBorder,
  );

  return base.copyWith(
    colorScheme: scheme,
    scaffoldBackgroundColor: SatColors.space,
    textTheme: base.textTheme.apply(
      bodyColor: SatColors.silver,
      displayColor: SatColors.silver,
    ),
    appBarTheme: const AppBarTheme(
      backgroundColor: SatColors.space,
      foregroundColor: SatColors.silver,
      elevation: 0,
      centerTitle: false,
      titleTextStyle: TextStyle(
        color: SatColors.silver,
        fontSize: 18,
        fontWeight: FontWeight.w800,
        letterSpacing: 1.0,
      ),
    ),
    cardTheme: CardThemeData(
      color: SatColors.panel,
      elevation: 0,
      margin: EdgeInsets.zero,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(SatRadii.panel),
        side: const BorderSide(color: SatColors.panelBorder, width: 0.8),
      ),
    ),
    dividerTheme: const DividerThemeData(
      color: SatColors.panelBorder,
      thickness: 0.7,
      space: 1,
    ),
    filledButtonTheme: FilledButtonThemeData(
      style: FilledButton.styleFrom(
        backgroundColor: SatColors.blue,
        foregroundColor: Colors.white,
        disabledBackgroundColor: SatColors.panelBorder,
        disabledForegroundColor: SatColors.silverDim,
        padding: const EdgeInsets.symmetric(horizontal: 22, vertical: 15),
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(SatRadii.control),
        ),
        textStyle: const TextStyle(
          fontSize: 12,
          fontWeight: FontWeight.w800,
          letterSpacing: 1.1,
        ),
      ),
    ),
    outlinedButtonTheme: OutlinedButtonThemeData(
      style: OutlinedButton.styleFrom(
        foregroundColor: SatColors.silver,
        side: const BorderSide(color: SatColors.panelBorder),
        padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 14),
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(SatRadii.control),
        ),
      ),
    ),
    progressIndicatorTheme: const ProgressIndicatorThemeData(
      color: SatColors.blueBright,
      linearTrackColor: SatColors.panelBorder,
    ),
    inputDecorationTheme: InputDecorationTheme(
      filled: true,
      fillColor: SatColors.navy,
      labelStyle: SatText.muted,
      hintStyle: SatText.muted,
      border: OutlineInputBorder(
        borderRadius: BorderRadius.circular(SatRadii.control),
        borderSide: const BorderSide(color: SatColors.panelBorder),
      ),
      enabledBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(SatRadii.control),
        borderSide: const BorderSide(color: SatColors.panelBorder),
      ),
      focusedBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(SatRadii.control),
        borderSide: const BorderSide(color: SatColors.blueBright, width: 1.4),
      ),
    ),
  );
}

/// Full-page background used by SatGuard screens.
class SatPageBackground extends StatelessWidget {
  const SatPageBackground({
    super.key,
    required this.child,
    this.padding = EdgeInsets.zero,
  });

  final Widget child;
  final EdgeInsetsGeometry padding;

  @override
  Widget build(BuildContext context) {
    return DecoratedBox(
      decoration: const BoxDecoration(
        gradient: LinearGradient(
          begin: Alignment.topCenter,
          end: Alignment.bottomCenter,
          colors: [SatColors.navy, SatColors.space, SatColors.space],
          stops: [0, 0.42, 1],
        ),
      ),
      child: Stack(
        children: [
          Positioned(
            top: -110,
            right: -100,
            child: IgnorePointer(
              child: Container(
                width: 260,
                height: 260,
                decoration: BoxDecoration(
                  shape: BoxShape.circle,
                  border: Border.all(
                    color: SatColors.blue.withValues(alpha: 0.08),
                    width: 1,
                  ),
                ),
              ),
            ),
          ),
          Padding(padding: padding, child: child),
        ],
      ),
    );
  }
}

/// Standard bordered panel. Use [accent] sparingly for emphasis.
class SatPanel extends StatelessWidget {
  const SatPanel({
    super.key,
    required this.child,
    this.padding = const EdgeInsets.all(SatSpacing.lg),
    this.accent,
    this.gradient = false,
  });

  final Widget child;
  final EdgeInsetsGeometry padding;
  final Color? accent;
  final bool gradient;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: padding,
      decoration: BoxDecoration(
        color: gradient ? null : SatColors.panel,
        gradient: gradient
            ? const LinearGradient(
                begin: Alignment.topLeft,
                end: Alignment.bottomRight,
                colors: [SatColors.panelRaised, SatColors.panel],
              )
            : null,
        borderRadius: BorderRadius.circular(SatRadii.panel),
        border: Border.all(
          color: accent?.withValues(alpha: 0.55) ?? SatColors.panelBorder,
          width: accent == null ? 0.8 : 1.1,
        ),
      ),
      child: child,
    );
  }
}

/// Consistent section heading with optional trailing content.
class SatSectionHeader extends StatelessWidget {
  const SatSectionHeader({
    super.key,
    required this.title,
    this.subtitle,
    this.eyebrow,
    this.trailing,
  });

  final String title;
  final String? subtitle;
  final String? eyebrow;
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    return Row(
      crossAxisAlignment: CrossAxisAlignment.center,
      children: [
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (eyebrow != null) ...[
                Text(eyebrow!.toUpperCase(), style: SatText.eyebrow),
                const SizedBox(height: SatSpacing.xs),
              ],
              Text(title, style: SatText.title),
              if (subtitle != null) ...[
                const SizedBox(height: 3),
                Text(subtitle!, style: SatText.muted),
              ],
            ],
          ),
        ),
        if (trailing != null) ...[
          const SizedBox(width: SatSpacing.md),
          trailing!,
        ],
      ],
    );
  }
}

enum SatStatus { active, inactive, warning, critical, info }

/// Compact status indicator. Colours have consistent meanings app-wide.
class SatStatusBadge extends StatelessWidget {
  const SatStatusBadge({
    super.key,
    required this.label,
    required this.status,
    this.showDot = true,
  });

  final String label;
  final SatStatus status;
  final bool showDot;

  Color get _color => switch (status) {
        SatStatus.active => SatColors.green,
        SatStatus.inactive => SatColors.silverDim,
        SatStatus.warning => SatColors.amber,
        SatStatus.critical => SatColors.red,
        SatStatus.info => SatColors.blueBright,
      };

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
      decoration: BoxDecoration(
        color: _color.withValues(alpha: 0.10),
        borderRadius: BorderRadius.circular(SatRadii.pill),
        border: Border.all(color: _color.withValues(alpha: 0.38)),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          if (showDot) ...[
            Container(
              width: 6,
              height: 6,
              decoration: BoxDecoration(color: _color, shape: BoxShape.circle),
            ),
            const SizedBox(width: 7),
          ],
          Text(
            label.toUpperCase(),
            style: TextStyle(
              color: _color,
              fontSize: 9,
              fontWeight: FontWeight.w800,
              letterSpacing: 1.0,
            ),
          ),
        ],
      ),
    );
  }
}

/// Small telemetry card for values such as tracked satellites or C/N0.
class SatMetricCard extends StatelessWidget {
  const SatMetricCard({
    super.key,
    required this.label,
    required this.value,
    this.unit,
    this.icon,
    this.caption,
    this.accent = SatColors.blueBright,
  });

  final String label;
  final String value;
  final String? unit;
  final IconData? icon;
  final String? caption;
  final Color accent;

  @override
  Widget build(BuildContext context) {
    return SatPanel(
      padding: const EdgeInsets.all(SatSpacing.md),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              if (icon != null) ...[
                Icon(icon, size: 14, color: accent),
                const SizedBox(width: 6),
              ],
              Expanded(
                child: Text(
                  label.toUpperCase(),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: SatText.eyebrow,
                ),
              ),
            ],
          ),
          const SizedBox(height: SatSpacing.md),
          FittedBox(
            fit: BoxFit.scaleDown,
            alignment: Alignment.centerLeft,
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.baseline,
              textBaseline: TextBaseline.alphabetic,
              children: [
                Text(value, style: SatText.metric.copyWith(color: accent)),
                if (unit != null) ...[
                  const SizedBox(width: 5),
                  Text(unit!, style: SatText.muted),
                ],
              ],
            ),
          ),
          if (caption != null) ...[
            const SizedBox(height: 5),
            Text(caption!, style: SatText.muted),
          ],
        ],
      ),
    );
  }
}

enum SatButtonStyle { primary, secondary, danger }

/// Shared action button with optional loading state.
class SatPrimaryButton extends StatelessWidget {
  const SatPrimaryButton({
    super.key,
    required this.label,
    required this.onPressed,
    this.icon,
    this.busy = false,
    this.enabled = true,
    this.style = SatButtonStyle.primary,
    this.expand = true,
  });

  final String label;
  final VoidCallback? onPressed;
  final IconData? icon;
  final bool busy;
  final bool enabled;
  final SatButtonStyle style;
  final bool expand;

  @override
  Widget build(BuildContext context) {
    final isEnabled = enabled && !busy && onPressed != null;

    final Widget button = switch (style) {
      SatButtonStyle.primary => FilledButton(
          onPressed: isEnabled ? onPressed : null,
          child: _content(),
        ),
      SatButtonStyle.secondary => OutlinedButton(
          onPressed: isEnabled ? onPressed : null,
          child: _content(),
        ),
      SatButtonStyle.danger => FilledButton(
          onPressed: isEnabled ? onPressed : null,
          style: FilledButton.styleFrom(
            backgroundColor: SatColors.redDeep,
            foregroundColor: Colors.white,
          ),
          child: _content(),
        ),
    };

    return expand ? SizedBox(width: double.infinity, child: button) : button;
  }

  Widget _content() {
    if (busy) {
      return const SizedBox(
        width: 18,
        height: 18,
        child: CircularProgressIndicator(strokeWidth: 2),
      );
    }
    return Row(
      mainAxisSize: MainAxisSize.min,
      mainAxisAlignment: MainAxisAlignment.center,
      children: [
        if (icon != null) ...[
          Icon(icon, size: 17),
          const SizedBox(width: 9),
        ],
        Text(label.toUpperCase()),
      ],
    );
  }
}

enum SatNoticeType { info, success, warning, error }

/// Inline notice for permissions, connection issues and security events.
class SatNoticeBanner extends StatelessWidget {
  const SatNoticeBanner({
    super.key,
    required this.message,
    this.title,
    this.type = SatNoticeType.info,
    this.icon,
  });

  final String message;
  final String? title;
  final SatNoticeType type;
  final IconData? icon;

  Color get _color => switch (type) {
        SatNoticeType.info => SatColors.blueBright,
        SatNoticeType.success => SatColors.green,
        SatNoticeType.warning => SatColors.amber,
        SatNoticeType.error => SatColors.red,
      };

  IconData get _icon => icon ??
      switch (type) {
        SatNoticeType.info => Icons.info_outline,
        SatNoticeType.success => Icons.check_circle_outline,
        SatNoticeType.warning => Icons.warning_amber_rounded,
        SatNoticeType.error => Icons.error_outline,
      };

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.all(SatSpacing.md),
      decoration: BoxDecoration(
        color: _color.withValues(alpha: 0.08),
        borderRadius: BorderRadius.circular(SatRadii.control),
        border: Border.all(color: _color.withValues(alpha: 0.35)),
      ),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(_icon, color: _color, size: 19),
          const SizedBox(width: SatSpacing.md),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                if (title != null) ...[
                  Text(
                    title!,
                    style: TextStyle(
                      color: _color,
                      fontWeight: FontWeight.w800,
                      fontSize: 12,
                    ),
                  ),
                  const SizedBox(height: 3),
                ],
                Text(message, style: SatText.body),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

/// Signal-strength bar with a consistent track and fill.
class SatSignalBar extends StatelessWidget {
  const SatSignalBar({
    super.key,
    required this.value,
    this.height = 6,
    this.color,
    this.showPercentage = false,
  });

  /// Expected range: 0.0 to 1.0.
  final double value;
  final double height;
  final Color? color;
  final bool showPercentage;

  @override
  Widget build(BuildContext context) {
    final normalized = value.clamp(0.0, 1.0).toDouble();
    final fill = color ??
        (normalized >= 0.65
            ? SatColors.cyan
            : normalized >= 0.35
                ? SatColors.amber
                : SatColors.red);

    return Row(
      children: [
        Expanded(
          child: ClipRRect(
            borderRadius: BorderRadius.circular(SatRadii.pill),
            child: LinearProgressIndicator(
              value: normalized,
              minHeight: height,
              backgroundColor: SatColors.panelBorder,
              valueColor: AlwaysStoppedAnimation<Color>(fill),
            ),
          ),
        ),
        if (showPercentage) ...[
          const SizedBox(width: 9),
          Text(
            '${(normalized * 100).round()}%',
            style: SatText.muted,
          ),
        ],
      ],
    );
  }
}

/// A restrained technical separator, optionally labelled.
class SatDivider extends StatelessWidget {
  const SatDivider({super.key, this.label});

  final String? label;

  @override
  Widget build(BuildContext context) {
    if (label == null) {
      return const Divider(color: SatColors.panelBorder, height: 1);
    }

    return Row(
      children: [
        const Expanded(
          child: Divider(color: SatColors.panelBorder, height: 1),
        ),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: SatSpacing.md),
          child: Text(label!.toUpperCase(), style: SatText.eyebrow),
        ),
        const Expanded(
          child: Divider(color: SatColors.panelBorder, height: 1),
        ),
      ],
    );
  }
}
