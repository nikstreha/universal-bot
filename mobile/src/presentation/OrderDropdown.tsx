import React, {useRef, useState, type ComponentRef} from 'react';
import {Modal, Pressable, StyleSheet, Text, View, useWindowDimensions} from 'react-native';
import type {CatalogOrder} from '../domain/models';
import type {GridPalette} from './MediaGrid';

const labels: Record<CatalogOrder, string> = {desc: 'Сначала новые', asc: 'Сначала старые'};
const menuWidth = 188;

export function OrderDropdown({order, onChange, color}: {
  order: CatalogOrder;
  onChange: (order: CatalogOrder) => void;
  color: GridPalette;
}) {
  const button = useRef<ComponentRef<typeof Pressable>>(null);
  const {width} = useWindowDimensions();
  const [anchor, setAnchor] = useState<{top: number; left: number} | null>(null);
  const close = () => setAnchor(null);
  const open = () => button.current?.measureInWindow((x, y, w, h) => {
    setAnchor({top: y + h + 4, left: Math.max(8, Math.min(x + w - menuWidth, width - menuWidth - 8))});
  });

  return <>
    <Pressable ref={button} accessibilityRole="button" accessibilityLabel={`Порядок. ${labels[order]}`}
      accessibilityState={{expanded: anchor !== null}} onPress={open}
      style={({pressed}) => [styles.trigger, {borderColor: color.line, backgroundColor: color.surface, opacity: pressed ? 0.65 : 1}]}>
      <Text numberOfLines={1} style={{color: color.ink, flexShrink: 1}}>{labels[order]}</Text>
      <Text style={{color: color.muted}}>⌄</Text>
    </Pressable>
    <Modal transparent statusBarTranslucent navigationBarTranslucent visible={anchor !== null} onRequestClose={close}>
      <Pressable accessible={false} onPress={close} style={StyleSheet.absoluteFill}/>
      {anchor && <View accessibilityRole="menu" style={[styles.menu, anchor, {backgroundColor: color.bg, borderColor: color.line}]}>
        {(['desc', 'asc'] as const).map(value => <Pressable key={value} accessibilityRole="menuitem"
          accessibilityState={{selected: value === order}} onPress={() => {close(); onChange(value);}}
          style={({pressed}) => [styles.option, {backgroundColor: pressed || value === order ? color.surface : color.bg}]}>
          <Text style={{color: color.ink, flex: 1}}>{labels[value]}</Text>
          {value === order && <Text style={{color: color.accent}}>✓</Text>}
        </Pressable>)}
      </View>}
    </Modal>
  </>;
}

const styles = StyleSheet.create({
  trigger: {minHeight: 44, flexShrink: 1, flexDirection: 'row', alignItems: 'center', gap: 8, paddingHorizontal: 10, borderWidth: 1, borderRadius: 8},
  menu: {position: 'absolute', width: menuWidth, borderWidth: 1, borderRadius: 12, padding: 4, elevation: 10},
  option: {minHeight: 46, flexDirection: 'row', alignItems: 'center', gap: 10, paddingHorizontal: 12, borderRadius: 8},
});
