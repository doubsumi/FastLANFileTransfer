using System.Collections;
using System.Runtime.CompilerServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Effects;

namespace Qingzhou.Windows.Presentation.Wpf;

/// <summary>
/// Shared appearance rules for both clients:
/// - component/card opacity follows the background slider with a 0.1 floor at 100%;
/// - above 80%, all text and borders gain a subtle luminous glow.
/// </summary>
internal static class AppearanceEffects
{
    public static double CardAlpha(double opacity) =>
        1.0 - 0.9 * Math.Clamp(opacity, 0.0, 1.0);

    public static double GlowStrength(double opacity) =>
        Math.Clamp((opacity - 0.8) / 0.2, 0.0, 1.0);

    /// <summary>
    /// Text, foreground and overlay brushes stay fully opaque so content remains readable
    /// while the panel/card fills become translucent.
    /// </summary>
    private static bool KeepOpaque(string key) =>
        key.Contains("Text") || key.Contains("Foreground") ||
        key is "WindowBackgroundBrush" or "HoverOverlayBrush" or "ScrimBrush" or "OnAccentBrush";

    /// <summary>
    /// Replaces every component fill / border brush in a freshly loaded theme dictionary with a
    /// new brush whose alpha is scaled by cardAlpha. The dictionary is then swapped in as a whole
    /// (see App.ApplyOpacity), which forces every DynamicResource reference - cards, list rows,
    /// buttons and the settings modal - to re-evaluate. Mutating an existing brush in place is not
    /// reliable because theme brushes may be frozen by the style system.
    /// </summary>
    public static void ScaleDictionary(ResourceDictionary dictionary, double opacity)
    {
        var cardAlpha = CardAlpha(opacity);
        var keys = new List<string>();
        foreach (var key in dictionary.Keys)
            if (key is string k && dictionary[k] is SolidColorBrush && !KeepOpaque(k)) keys.Add(k);

        foreach (var key in keys)
        {
            var brush = (SolidColorBrush)dictionary[key]!;
            var original = brush.Color;
            var alpha = (byte)Math.Round(original.A * cardAlpha);
            var scaled = Color.FromArgb(alpha, original.R, original.G, original.B);
            if (scaled == original) continue;
            dictionary[key] = new SolidColorBrush(scaled);
        }
    }

    private sealed class EffectSlot
    {
        public Effect? Original;
    }

    private static readonly ConditionalWeakTable<DependencyObject, EffectSlot> OriginalEffects = new();

    /// <summary>
    /// Applies a faint white glow to every TextBlock and to every bordered Border when opacity &gt; 80%.
    /// </summary>
    public static void ApplyGlow(Visual root, double opacity)
    {
        var strength = GlowStrength(opacity);
        ApplyGlowRecursive(root, strength);
    }

    private static void ApplyGlowRecursive(Visual visual, double strength)
    {
        if (visual is TextBlock text)
        {
            ApplyEffect(text, strength, isText: true);
        }
        else if (visual is Border border && border.BorderThickness != default &&
                 border.BorderBrush is not null && border.BorderBrush != Brushes.Transparent)
        {
            ApplyEffect(border, strength, isText: false);
        }

        var count = VisualTreeHelper.GetChildrenCount(visual);
        for (var i = 0; i < count; i++)
        {
            if (VisualTreeHelper.GetChild(visual, i) is Visual child) ApplyGlowRecursive(child, strength);
        }
    }

    private static void ApplyEffect(DependencyObject element, double strength, bool isText)
    {
        var slot = OriginalEffects.GetValue(element, _ => new EffectSlot());
        if (slot.Original is null && element is UIElement ui && ui.Effect is not null)
        {
            slot.Original = ui.Effect;
        }

        if (element is not UIElement target) return;
        if (strength <= 0)
        {
            if (slot.Original is not null) target.Effect = slot.Original;
            else target.ClearValue(UIElement.EffectProperty);
            return;
        }

        // Keep the existing drop shadow on modal cards / switch knobs instead of replacing it.
        if (!isText && slot.Original is not null) return;

        target.Effect = new DropShadowEffect
        {
            BlurRadius = 3.0 + 4.0 * strength,
            ShadowDepth = 0,
            Direction = 0,
            Color = Colors.White,
            Opacity = (isText ? 0.22 : 0.18) + (isText ? 0.24 : 0.20) * strength
        };
    }
}
